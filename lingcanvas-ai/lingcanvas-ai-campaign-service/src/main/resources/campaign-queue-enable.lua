local meta = redis.call('HMGET', KEYS[1], 'epoch', 'state', 'node', 'total')
local node = string.match(redis.call('INFO', 'server'), 'run_id:([^%c]+)')
if not node or meta[1] ~= ARGV[1] or (meta[2] ~= 'PREPARING' and meta[2] ~= 'OPEN') or meta[3] ~= node
    or redis.call('GET', KEYS[2]) ~= meta[4]
    or redis.call('HGET', KEYS[8], 'epoch') ~= ARGV[1] then return 'NOT_READY' end
for i = 3, 5 do
    if redis.call('HLEN', KEYS[i]) ~= 1 or redis.call('HGET', KEYS[i], '_') ~= ARGV[1] then return 'NOT_READY' end
end
if redis.call('ZCARD', KEYS[6]) ~= 1 or redis.call('ZSCORE', KEYS[6], '_') ~= 'inf' then return 'NOT_READY' end
redis.call('HSET', KEYS[1], 'state', 'OPEN')
return 'OPEN'
