-- KEYS: reservation, pending, stream. ARGV: id, minimum idle milliseconds
if redis.call('TYPE', KEYS[1]).ok ~= 'hash' then return 0 end
local streamType = redis.call('TYPE', KEYS[3]).ok
if streamType ~= 'none' and streamType ~= 'stream' then return 0 end
if redis.call('HGET', KEYS[1], 'state') ~= 'PROCESSING' then
    redis.call('ZREM', KEYS[2], ARGV[1])
    return 1
end
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local last = tonumber(redis.call('ZSCORE', KEYS[2], ARGV[1]))
if not last or now - last < tonumber(ARGV[2]) then return 1 end
redis.call('XADD', KEYS[3], '*', 'id', ARGV[1],
    'userId', redis.call('HGET', KEYS[1], 'userId'),
    'voucherId', redis.call('HGET', KEYS[1], 'voucherId'),
    'acceptedAt', redis.call('HGET', KEYS[1], 'acceptedAt'))
redis.call('ZADD', KEYS[2], now, ARGV[1])
return 1
