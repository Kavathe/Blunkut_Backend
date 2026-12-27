-- One key = a route bucket. Three same-slot keys = bucket, FIFO and last-seen deadlines.
-- Result: 0 admitted, -1 rate limited, -2 room full, positive = current 1-based position.
local rate, capacity = tonumber(ARGV[1]), tonumber(ARGV[2])
local clock = redis.call('TIME')
local now = tonumber(clock[1]) * 1000 + math.floor(tonumber(clock[2]) / 1000)
local saved = redis.call('HMGET', KEYS[1], 'balance', 'at')
-- A token costs 1000 integer units. Each millisecond earns "rate" units.
local at = tonumber(saved[2]) or now
local balance = math.min(capacity * 1000, (tonumber(saved[1]) or capacity * 1000)
                        + math.max(0, now - at) * rate)
local ttl = math.max(1000, math.ceil(capacity * 1000 / rate) + 1000)
local result = -1
if #KEYS == 1 then
    if balance >= 1000 then result = 0 end
else
    local buyer, maxSize, lifetime = ARGV[3], tonumber(ARGV[4]), tonumber(ARGV[5])
    ttl = math.max(ttl, lifetime + 1000)
    -- Bound cleanup work on Redis' event loop even after a mass disconnect.
    local expired = redis.call('ZRANGEBYSCORE', KEYS[3], '-inf', now, 'LIMIT', 0, 128)
    if #expired > 0 then
        redis.call('ZREM', KEYS[2], unpack(expired))
        redis.call('ZREM', KEYS[3], unpack(expired))
    end
    local deadline = tonumber(redis.call('ZSCORE', KEYS[3], buyer))
    if deadline and deadline <= now then
        redis.call('ZREM', KEYS[2], buyer)
        redis.call('ZREM', KEYS[3], buyer)
    end
    local rank = redis.call('ZRANK', KEYS[2], buyer)
    local ahead = rank or redis.call('ZCARD', KEYS[2])
    -- An earlier waiter retains one available token. Any buyer in the funded prefix
    -- can retry first without taking capacity reserved for someone ahead.
    if balance >= (ahead + 1) * 1000 then
        if rank then
            redis.call('ZREM', KEYS[2], buyer)
            redis.call('ZREM', KEYS[3], buyer)
        end
        result = 0
    elseif not rank and ahead >= maxSize then
        result = -2
    else
        if not rank then
            local seq = redis.call('HINCRBY', KEYS[1], 'seq', 1)
            redis.call('ZADD', KEYS[2], seq, buyer)
        end
        redis.call('ZADD', KEYS[3], now + lifetime, buyer)
        result = ahead + 1
    end
    redis.call('PEXPIRE', KEYS[2], ttl)
    redis.call('PEXPIRE', KEYS[3], ttl)
end
if result == 0 then balance = balance - 1000 end
redis.call('HSET', KEYS[1], 'balance', balance, 'at', math.max(now, at))
redis.call('PEXPIRE', KEYS[1], ttl)
return result
