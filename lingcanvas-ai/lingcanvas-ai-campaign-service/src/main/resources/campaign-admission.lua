-- Balances use thousandths of a token so Redis TIME can be used in milliseconds.
local rate = tonumber(ARGV[1])
local capacity = tonumber(ARGV[2]) * 1000
local now = redis.call('TIME')
local ms = tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000)
local state = redis.call('HMGET', KEYS[1], 'tokens', 'time')
local prior = tonumber(state[2]) or ms
ms = math.max(ms, prior)
local tokens = math.min(capacity, (tonumber(state[1]) or capacity) + math.min(ms-prior, math.ceil(capacity/rate)) * rate)
local accepted = 0
if tokens >= 1000 then
    tokens = tokens - 1000
    accepted = 1
end
redis.call('HSET', KEYS[1], 'tokens', tokens, 'time', ms)
redis.call('PEXPIRE', KEYS[1], math.max(1000, 2*math.ceil(capacity/rate)))
return accepted
