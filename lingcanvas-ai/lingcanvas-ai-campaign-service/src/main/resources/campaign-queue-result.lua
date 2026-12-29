local reservation, target = ARGV[2], ARGV[3]
local meta = redis.call('HMGET', KEYS[1], 'epoch', 'node', 'total', 'state')
local node = string.match(redis.call('INFO', 'server'), 'run_id:([^%c]+)')
if not node or meta[1] ~= ARGV[1] or meta[2] ~= node or meta[4] == 'REBUILDING'
    or redis.call('HGET', KEYS[8], 'epoch') ~= ARGV[1] then return 'NOT_READY' end
for i = 3, 5 do
    if redis.call('HGET', KEYS[i], '_') ~= ARGV[1] then return 'NOT_READY' end
end
if redis.call('ZSCORE', KEYS[6], '_') ~= 'inf' then return 'NOT_READY' end
local raw = redis.call('HGET', KEYS[5], reservation)
if not raw then return 'NOT_READY' end
local ok, hold = pcall(cjson.decode, raw)
local function validId(value)
    return type(value) == 'string' and string.match(value, '^[1-9]%d*$')
        and (#value < 19 or (#value == 19 and value <= '9223372036854775807'))
end
if not ok or type(hold) ~= 'table' or not validId(hold.user) or not validId(hold.purchase)
    or type(hold.request) ~= 'string' or #hold.request > 96
    or not string.match(hold.request, '^[%w_%-][%w._%-]*$')
    or type(hold.version) ~= 'number' or hold.version < 0 or hold.version >= 2147483647
    or hold.version % 1 ~= 0 then return 'NOT_READY' end
local orphan = ARGV[4] == '' and ARGV[5] == '' and target == 'RELEASED'
if not orphan and hold.purchase ~= ARGV[4] then return 'PURCHASE_MISMATCH' end
if not orphan and hold.user ~= ARGV[5] then return 'OWNER_MISMATCH' end
local stock, total = redis.call('GET', KEYS[2]), tonumber(meta[3])
if not stock or (stock ~= '0' and not string.match(stock, '^[1-9]%d*$')) or not total
    or total < 1 or total > 2147483647 or total % 1 ~= 0 or tonumber(stock) > total then return 'NOT_READY' end
local requestKey = hold.user .. ':' .. hold.request
local userBinding = redis.call('HGET', KEYS[3], hold.user)
local requestBinding = redis.call('HGET', KEYS[4], requestKey)
local pending = redis.call('ZSCORE', KEYS[6], reservation)
if hold.state == 'RELEASING' or hold.state == 'RESERVING' then return 'INCOMPLETE_WRITE' end
if hold.state == 'RELEASED' then
    if hold.releaseApplied ~= true or userBinding == reservation or pending then
        return 'INCOMPLETE_WRITE'
    end
    if hold.persistent == true then
        if orphan then return 'OWNER_MISMATCH' end
        if requestBinding ~= reservation then return 'INCOMPLETE_WRITE' end
    else
        -- Orphan release (persistent == false) or legacy pre-C02 format (persistent == nil):
        -- request mapping must be cleared so the original key can be re-submitted after ABORTED guard.
        if not orphan and hold.persistent == false then return 'OWNER_MISMATCH' end
        if requestBinding == reservation then return 'INCOMPLETE_WRITE' end
    end
    if target == 'RELEASED' or target == 'CONFIRMED' or target == 'QUEUED' then return 'OK' end
    return 'NOT_READY'
end
if userBinding ~= reservation or requestBinding ~= reservation then return 'NOT_READY' end
if hold.state == 'SOLD' then
    if pending then return 'INCOMPLETE_WRITE' end
    if target == 'SOLD' or target == 'CONFIRMED' or target == 'QUEUED' then return 'OK' end
    return 'NOT_READY'
end
if hold.state ~= 'HELD' and hold.state ~= 'CONFIRMED' then return 'NOT_READY' end
if target == 'QUEUED' then
    redis.call('ZREM', KEYS[6], reservation)
    return 'OK'
end
if target ~= 'RELEASED' and target ~= 'SOLD' and target ~= 'CONFIRMED' then return 'NOT_READY' end
if target == hold.state then
    if pending then return 'INCOMPLETE_WRITE' end
    return 'OK'
end
if orphan and hold.state ~= 'HELD' then return 'OWNER_MISMATCH' end
hold.version = hold.version + 1
local started
if target == 'RELEASED' then
    if tonumber(stock) >= total then return 'NOT_READY' end
    hold.state = 'RELEASING'
    started = cjson.encode(hold)
    hold.releaseApplied = true
    hold.persistent = not orphan
end
hold.state = target
local completed = cjson.encode(hold)
if target == 'RELEASED' then
    redis.call('HSET', KEYS[5], reservation, started)
    redis.call('INCR', KEYS[2])
    if userBinding == reservation then
        redis.call('HDEL', KEYS[3], hold.user)
    end
    -- Durable rejected/released purchases retain requests[user:request] -> reservation in the current epoch;
    -- only ABORTED orphan placeholders remove their own request mapping to allow same-key retry.
    if orphan and requestBinding == reservation then
        redis.call('HDEL', KEYS[4], requestKey)
    end
end
redis.call('ZREM', KEYS[6], reservation)
redis.call('HSET', KEYS[5], reservation, completed)
return 'OK'
