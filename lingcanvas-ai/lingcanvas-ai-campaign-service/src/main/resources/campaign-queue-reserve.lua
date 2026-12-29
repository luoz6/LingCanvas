local types = {'hash','string','hash','hash','hash','zset','hash','hash'}
for i, expected in ipairs(types) do
    local actual = redis.call('TYPE', KEYS[i]).ok
    if actual ~= expected and not (i == 7 and actual == 'none') then return 'NOT_READY' end
end
local meta = redis.call('HMGET', KEYS[1], 'epoch','state','node','package','version','price','credits',
    'start','end','total','rate','burst','maxHolds')
local node = string.match(redis.call('INFO', 'server'), 'run_id:([^%c]+)')
if not node or meta[1] ~= ARGV[1] or meta[2] ~= 'OPEN' or meta[3] ~= node
    or redis.call('HGET', KEYS[8], 'epoch') ~= ARGV[1] then return 'NOT_READY' end
for i = 3, 5 do
    if redis.call('HGET', KEYS[i], '_') ~= ARGV[1] then return 'NOT_READY' end
end
if redis.call('ZSCORE', KEYS[6], '_') ~= 'inf' then return 'NOT_READY' end
local rawStock = redis.call('GET', KEYS[2])
local stock, total = tonumber(rawStock), tonumber(meta[10])
local startAt, endAt = tonumber(meta[8]), tonumber(meta[9])
local rate, burst, maxHolds = tonumber(meta[11]), tonumber(meta[12]), tonumber(meta[13])
local divisor = tonumber(ARGV[10])
if not rawStock or (rawStock ~= '0' and not string.match(rawStock, '^[1-9]%d*$'))
    or not stock or not total or total < 1 or total > 2147483647 or total % 1 ~= 0 or stock > total
    or not startAt or not endAt or startAt >= endAt or not rate or rate < 1 or not burst or burst < 1
    or not maxHolds or maxHolds < 1 or not meta[4] or not meta[5] or not meta[6] or not meta[7]
    or (divisor ~= 1 and divisor ~= 2 and divisor ~= 4) then
    return 'NOT_READY'
end
local user, request, reservation = ARGV[2], ARGV[3], ARGV[6]
local requestKey = user .. ':' .. request
local function hold(id)
    local encoded = redis.call('HGET', KEYS[5], id)
    if not encoded then return nil end
    local ok, value = pcall(cjson.decode, encoded)
    if ok and type(value) == 'table' then return value end
end
local same = redis.call('HGET', KEYS[4], requestKey)
if same then
    local prior = hold(same)
    if not prior or prior.user ~= user or prior.request ~= request or not prior.hash then
        return 'NOT_READY'
    end
    if prior.state == 'HELD' or prior.state == 'CONFIRMED' or prior.state == 'SOLD' then
        return prior.hash == ARGV[4] and 'REPLAY' or 'CONFLICT'
    end
    if prior.state == 'RELEASED' then
        -- Only a durably accepted persistent release (never an ABORTED orphan or incomplete write)
        -- may serve as an in-epoch replay/conflict hint before verifying on MySQL primary.
        if prior.persistent == true and prior.releaseApplied == true and prior.purchase then
            return prior.hash == ARGV[4] and 'REPLAY' or 'CONFLICT'
        end
        return 'NOT_READY'
    end
    return 'NOT_READY'
end
local time = redis.call('TIME')
local now = time[1] * 1000 + math.floor(time[2] / 1000)
if now < startAt or now >= endAt then return 'NOT_OPEN' end
if meta[4] ~= ARGV[7] or meta[5] ~= ARGV[8] or meta[6] ~= ARGV[9] then return 'PRICE_CHANGED' end
local binding = redis.call('HGET', KEYS[3], user)
if binding then
    local existing = hold(binding)
    if not existing or existing.user ~= user then return 'NOT_READY' end
    if existing.state == 'SOLD' then return 'ALREADY_PURCHASED' end
    if existing.state == 'HELD' or existing.state == 'CONFIRMED' then return 'ALREADY_HELD' end
    return 'NOT_READY'
end
if stock == 0 then return 'SOLD_OUT' end
if redis.call('HLEN', KEYS[5]) - 1 >= maxHolds then return 'CAPACITY' end
if redis.call('HEXISTS', KEYS[5], reservation) == 1 then return 'NOT_READY' end
local gate = redis.call('HMGET', KEYS[7], 'tokens', 'time')
rate, burst = math.max(1, math.floor(rate / divisor)), math.max(1, math.floor(burst / divisor))
local previous = tonumber(gate[2]) or now
now = math.max(now, previous)
local capacity = burst * 1000
local tokens = math.min(capacity, (tonumber(gate[1]) or capacity) + (now - previous) * rate)
if tokens < 1000 then return 'BUSY' end
local data = {user=user, request=request, hash=ARGV[4], purchase=ARGV[5], state='RESERVING', version=0}
local start = cjson.encode(data)
data.state = 'HELD'
local complete = cjson.encode(data)
redis.call('HSET', KEYS[7], 'tokens', tokens - 1000, 'time', now)
redis.call('PEXPIRE', KEYS[7], math.max(1000, 2 * math.ceil(capacity / rate)))
redis.call('HSET', KEYS[5], reservation, start)
redis.call('ZADD', KEYS[6], now + 10000, reservation)
redis.call('DECR', KEYS[2])
redis.call('HSET', KEYS[3], user, reservation)
redis.call('HSET', KEYS[4], requestKey, reservation)
redis.call('HSET', KEYS[5], reservation, complete)
return 'CREATED'
