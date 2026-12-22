-- An epoch is initialized once. Any occupied key requires reconciliation.
for _, key in ipairs(KEYS) do
    if redis.call('EXISTS', key) == 1 then return 'NOT_READY' end
end
local node = string.match(redis.call('INFO', 'server'), 'run_id:([^%c]+)')
if not node then return 'NOT_READY' end
local clock = redis.call('TIME')
local now = clock[1] * 1000 + math.floor(clock[2] / 1000)
if now >= tonumber(ARGV[6]) then return 'NOT_OPEN' end
redis.call('SET', KEYS[2], ARGV[8])
for i = 3, 5 do redis.call('HSET', KEYS[i], '_', ARGV[1]) end
redis.call('ZADD', KEYS[6], '+inf', '_')
redis.call('HSET', KEYS[8], 'epoch', ARGV[1], 'version', '0')
redis.call('HSET', KEYS[1], 'epoch', ARGV[1], 'state', 'PREPARING', 'node', node,
    'package', ARGV[2], 'version', ARGV[3], 'price', ARGV[4], 'credits', ARGV[5],
    'start', ARGV[6], 'end', ARGV[7], 'total', ARGV[8],
    'rate', ARGV[9], 'burst', ARGV[10], 'maxHolds', ARGV[11])
return 'PREPARING'
