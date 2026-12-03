-- Retrying publication must never reset sold inventory.
-- KEYS: stock, activity, buyers; ARGV: stock, begin, end, state
local expected = {'string', 'hash', 'hash'}
for i = 1, #KEYS do
    local t = redis.call('TYPE', KEYS[i]).ok
    if t ~= 'none' and t ~= expected[i] then return 0 end
end
if redis.call('EXISTS', KEYS[2]) == 1 then
    if redis.call('EXISTS', KEYS[1]) == 0 then return 0 end
    return 1
end
if redis.call('EXISTS', KEYS[1]) == 1 or redis.call('EXISTS', KEYS[3]) == 1 then return 0 end
redis.call('SET', KEYS[1], ARGV[1])
redis.call('HSET', KEYS[2], 'begin', ARGV[2], 'end', ARGV[3], 'state', ARGV[4])
return 1
