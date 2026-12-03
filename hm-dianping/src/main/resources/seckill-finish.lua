-- KEYS: stock, buyers, reservation, pending. ARGV: orderId, userId, voucherId, terminal state
local expected = {'string', 'hash', 'hash', 'zset'}
for i = 1, #KEYS do
    local t = redis.call('TYPE', KEYS[i]).ok
    if t ~= 'none' and t ~= expected[i] then return 0 end
end
if redis.call('HGET', KEYS[3], 'id') ~= ARGV[1]
    or redis.call('HGET', KEYS[3], 'userId') ~= ARGV[2]
    or redis.call('HGET', KEYS[3], 'voucherId') ~= ARGV[3] then return 0 end
local state = redis.call('HGET', KEYS[3], 'state')
-- A stale SUCCESS outbox attempt must not resurrect a released reservation.
if state == 'FAILED' or state == 'CANCELLED' then return 1 end
if ARGV[4] == 'FAILED' or ARGV[4] == 'CANCELLED' then
    local stock = tonumber(redis.call('GET', KEYS[1]))
    if not stock or stock ~= math.floor(stock) then return 0 end
    if redis.call('HGET', KEYS[3], 'released') ~= '1' then
        redis.call('INCR', KEYS[1])
        redis.call('HSET', KEYS[3], 'released', '1')
    end
    -- Cancellation retains lifetime purchase eligibility; failed admission may retry.
    if ARGV[4] == 'FAILED' and redis.call('HGET', KEYS[2], ARGV[2]) == ARGV[1] then
        redis.call('HDEL', KEYS[2], ARGV[2])
    end
end
redis.call('HSET', KEYS[3], 'state', ARGV[4])
redis.call('ZREM', KEYS[4], ARGV[1])
return 1
