-- Only known activities and authenticated users reach this script.
local node = string.match(redis.call('INFO', 'server'), 'run_id:([^%c]+)')
local meta = redis.call('HMGET', KEYS[1], 'epoch', 'state', 'node')
if not node or meta[1] ~= ARGV[1] or meta[2] ~= 'OPEN' or meta[3] ~= node then return 'NOT_READY' end
local time = redis.call('TIME')
local now = time[1] * 1000 + math.floor(time[2] / 1000)
local bucket = redis.call('HMGET', KEYS[2], 'balance', 'at')
local at = tonumber(bucket[2]) or now
now = math.max(at, now)
local tokens = math.min(3000, (tonumber(bucket[1]) or 3000) + (now - at) * 2)
if tokens < 1000 then return 'BUSY' end
redis.call('HSET', KEYS[2], 'balance', tokens - 1000, 'at', now)
redis.call('PEXPIRE', KEYS[2], 10000)
return 'OK'
