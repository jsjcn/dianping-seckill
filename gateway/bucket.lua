-- Global bucket for seckill submissions. All gateway instances use Redis time.
local pending = redis.call('ZCARD', KEYS[1])
local maxRate, stopAt, burst = tonumber(ARGV[1]), tonumber(ARGV[2]), tonumber(ARGV[3])
local rate = maxRate * math.max(0, 1 - pending / stopAt)
local clock = redis.call('TIME')
local now = tonumber(clock[1]) * 1000 + math.floor(tonumber(clock[2]) / 1000)
local state = redis.call('HMGET', KEYS[2], 'time', 'tokens')
local last = tonumber(state[1]) or now
local tokens = tonumber(state[2]) or burst
tokens = math.min(burst, tokens + math.max(0, now - last) * rate / 1000)

local allow = 0
if rate == 0 then
    tokens = 0
elseif tokens >= 1 then
    tokens = tokens - 1
    allow = 1
end
redis.call('HSET', KEYS[2], 'time', math.max(now, last), 'tokens', tostring(tokens))
return allow
