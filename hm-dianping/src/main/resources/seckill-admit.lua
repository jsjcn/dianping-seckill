-- KEYS: stock, activity, buyers, reservation, pending index, stream
-- ARGV: voucherId, userId, orderId. IDs stay strings to avoid Lua long precision loss.
local expected = {'string', 'hash', 'hash', 'hash', 'zset', 'stream'}
for i = 1, #KEYS do
    local t = redis.call('TYPE', KEYS[i]).ok
    if t ~= 'none' and t ~= expected[i] then return 'UNAVAILABLE' end
end
local old = redis.call('HGET', KEYS[3], ARGV[2])
if old then return 'ACCEPTED|' .. old end
local stock = tonumber(redis.call('GET', KEYS[1]))
local beginTime = tonumber(redis.call('HGET', KEYS[2], 'begin'))
local endTime = tonumber(redis.call('HGET', KEYS[2], 'end'))
if not stock or not beginTime or not endTime then return 'UNAVAILABLE' end
if redis.call('HGET', KEYS[2], 'state') ~= 'ACTIVE' then return 'INACTIVE' end
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
if now < beginTime then return 'NOT_STARTED' end
if now >= endTime then return 'ENDED' end
if stock <= 0 then return 'SOLD_OUT' end
if stock ~= math.floor(stock) then return 'UNAVAILABLE' end
if redis.call('EXISTS', KEYS[4]) == 1 then return 'ID_CONFLICT' end
-- Check types before mutations. An XADD failure cannot consume stock.
redis.call('XADD', KEYS[6], '*', 'id', ARGV[3], 'userId', ARGV[2],
    'voucherId', ARGV[1], 'acceptedAt', tostring(now))
redis.call('DECR', KEYS[1])
redis.call('HSET', KEYS[3], ARGV[2], ARGV[3])
redis.call('HSET', KEYS[4], 'id', ARGV[3], 'userId', ARGV[2], 'voucherId', ARGV[1],
    'acceptedAt', tostring(now), 'state', 'PROCESSING', 'released', '0')
redis.call('ZADD', KEYS[5], now, ARGV[3])
return 'ACCEPTED|' .. ARGV[3]
