local op, source, version, rebuild, target = ARGV[1], ARGV[2], ARGV[3], ARGV[4], ARGV[5]
local meta, fence = KEYS[1], KEYS[8]

local function field(key, name)
    if redis.call('TYPE', key).ok == 'hash' then return redis.call('HGET', key, name) end
end

if op == 'cleanup' then
    if field(meta, 'epoch') == target
        or (field(fence, 'target') == target and field(fence, 'phase') ~= 'BLOCKED') then return 'NOT_READY' end
    redis.call('UNLINK', unpack(KEYS, 2, 6))
    return 'OK'
end

local node = string.match(redis.call('INFO', 'server'), 'run_id:([^%c]+)')
local function shaped()
    for i = 3, 5 do
        if field(KEYS[i], '_') ~= target then return false end
    end
    return redis.call('TYPE', KEYS[6]).ok == 'zset' and redis.call('ZSCORE', KEYS[6], '_') == 'inf'
end

if op == 'health' or op == 'stock' then
    if not node or field(meta, 'node') ~= node or field(meta, 'epoch') ~= target
        or field(meta, 'state') ~= 'OPEN' or field(fence, 'epoch') ~= target or not shaped() then return 'NOT_READY' end
    if redis.call('TYPE', KEYS[2]).ok ~= 'string' then return 'NOT_READY' end
    local stock, total = redis.call('GET', KEYS[2]), tonumber(field(meta, 'total'))
    if not total or (stock ~= '0' and not string.match(stock, '^[1-9]%d*$')) or tonumber(stock) > total then
        return 'NOT_READY'
    end
    local occupied = redis.call('HLEN', KEYS[3]) - 1
    local requestsLen = redis.call('HLEN', KEYS[4])
    local holdsLen = redis.call('HLEN', KEYS[5])
    if tonumber(stock) + occupied ~= total or requestsLen < occupied + 1
        or holdsLen < requestsLen then return 'NOT_READY' end
    return op == 'stock' and stock or 'OK'
end

if not node then return 'NOT_READY' end
local clock = redis.call('TIME')
if clock[1] * 1000 + math.floor(clock[2] / 1000) >= tonumber(ARGV[6]) then return 'NOT_READY' end
local function newer(other)
    return other and (#other > #version or (#other == #version and other > version))
end
local function ours()
    return field(fence, 'version') == version and field(fence, 'rebuild') == rebuild
        and field(fence, 'source') == source and field(fence, 'target') == target and field(fence, 'node') == node
        and field(meta, 'fenceVersion') == version
end

if op == 'fence' or op == 'block' then
    local previous = field(fence, 'version')
    if newer(previous) or newer(field(meta, 'fenceVersion')) then return 'NOT_READY' end
    if previous == version and not ours() and field(fence, 'rebuild') then return 'NOT_READY' end
    if op == 'fence' then
        if ours() and field(fence, 'phase') == 'STAGING' then return 'OK' end
        if previous == version then return 'NOT_READY' end
        for i = 2, 6 do
            if redis.call('EXISTS', KEYS[i]) == 1 then return 'NOT_READY' end
        end
    end
    -- Disable admission and old projections before touching the target namespace.
    redis.call('DEL', meta)
    redis.call('HSET', meta, 'epoch', source, 'state', 'REBUILDING', 'node', node, 'fenceVersion', version)
    redis.call('DEL', fence)
    local phase = op == 'fence' and 'INITIALIZING' or 'BLOCKED'
    redis.call('HSET', fence, 'epoch', source, 'version', version, 'rebuild', rebuild, 'source', source,
        'target', target, 'node', node, 'phase', phase)
    if op == 'block' then return 'OK' end
    redis.call('SET', KEYS[2], '0')
    for i = 3, 5 do redis.call('HSET', KEYS[i], '_', target) end
    redis.call('ZADD', KEYS[6], '+inf', '_')
    redis.call('HSET', fence, 'phase', 'STAGING')
    return 'OK'
end

if not ours() or not shaped() then return 'NOT_READY' end
local phase = field(fence, 'phase')
if op == 'publish' and phase == 'PUBLISHED' then
    return field(meta, 'epoch') == target and field(meta, 'node') == node and 'OK' or 'NOT_READY'
end
if phase ~= 'STAGING' or field(meta, 'state') ~= 'REBUILDING' or field(meta, 'epoch') ~= source then
    return 'NOT_READY'
end

if op == 'remove' or op == 'put' or op == 'verify' then
    for i = 7, #ARGV, 6 do
        local reservation, purchase, user, request, hash, state = unpack(ARGV, i, i + 5)
        if not reservation or not purchase or not user or not request or not hash or not state then return 'NOT_READY' end
        local requestKey = user .. ':' .. request
        local userBinding = field(KEYS[3], user)
        local requestBinding = field(KEYS[4], requestKey)
        if op == 'remove' then
            if userBinding ~= reservation or requestBinding ~= reservation then return 'NOT_READY' end
            redis.call('HDEL', KEYS[3], user)
            redis.call('HDEL', KEYS[4], requestKey)
            redis.call('HDEL', KEYS[5], reservation)
        elseif op == 'put' then
            if (userBinding and userBinding ~= reservation) or (requestBinding and requestBinding ~= reservation) then
                return 'NOT_READY'
            end
            local hold = cjson.encode({user=user, request=request, hash=hash, purchase=purchase, state=state, version=0})
            redis.call('HSET', KEYS[3], user, reservation)
            redis.call('HSET', KEYS[4], requestKey, reservation)
            redis.call('HSET', KEYS[5], reservation, hold)
        else
            local raw = field(KEYS[5], reservation)
            if userBinding ~= reservation or requestBinding ~= reservation or not raw then return 'NOT_READY' end
            local ok, hold = pcall(cjson.decode, raw)
            if not ok or type(hold) ~= 'table' or hold.user ~= user or hold.purchase ~= purchase
                or hold.request ~= request or hold.hash ~= hash or hold.state ~= state then return 'NOT_READY' end
        end
    end
    return 'OK'
end

if op ~= 'publish' then return 'NOT_READY' end
local stock, count, state = tonumber(ARGV[7]), tonumber(ARGV[8]), ARGV[9]
if stock + count ~= tonumber(ARGV[16]) or count > tonumber(ARGV[19]) or redis.call('ZCARD', KEYS[6]) ~= 1 then
    return 'NOT_READY'
end
for i = 3, 5 do
    if redis.call('HLEN', KEYS[i]) ~= count + 1 then return 'NOT_READY' end
end
redis.call('SET', KEYS[2], ARGV[7])
redis.call('DEL', KEYS[7])
redis.call('HSET', fence, 'epoch', target, 'phase', 'PUBLISHING')
redis.call('HSET', meta, 'epoch', target, 'state', state, 'node', node, 'package', ARGV[10],
    'version', ARGV[11], 'price', ARGV[12], 'credits', ARGV[13], 'start', ARGV[14], 'end', ARGV[15],
    'total', ARGV[16], 'rate', ARGV[17], 'burst', ARGV[18], 'maxHolds', ARGV[19])
redis.call('HSET', fence, 'phase', 'PUBLISHED')
return 'OK'
