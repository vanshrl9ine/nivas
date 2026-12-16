-- Issues a code, or refuses with the reason and how long to wait.
--
-- One script so that the checks and the writes are a single atomic step: two
-- concurrent requests for the same number cannot both pass the cooldown, and
-- cannot both squeeze under the quota. Doing this as GET-then-SET from Java is
-- exactly the race that lets a script send a hundred codes in a second.
--
-- KEYS[1] code hash      KEYS[2] cooldown key
-- KEYS[3] hourly quota   KEYS[4] daily quota
-- ARGV[1] code digest    ARGV[2] code ttl (s)   ARGV[3] cooldown (s)
-- ARGV[4] hourly limit   ARGV[5] daily limit
--
-- Returns {1, 0} on success, or {0, reason, retry_after_seconds}.

local cooldown = redis.call('TTL', KEYS[2])
if cooldown > 0 then
  return {0, 'cooldown', cooldown}
end

local hourly = tonumber(redis.call('GET', KEYS[3]) or '0')
if hourly >= tonumber(ARGV[4]) then
  return {0, 'hourly_quota', math.max(redis.call('TTL', KEYS[3]), 1)}
end

local daily = tonumber(redis.call('GET', KEYS[4]) or '0')
if daily >= tonumber(ARGV[5]) then
  return {0, 'daily_quota', math.max(redis.call('TTL', KEYS[4]), 1)}
end

-- Counting windows start at the first request, not on a clock boundary, so
-- there is no burst allowance at the top of every hour.
if redis.call('INCR', KEYS[3]) == 1 then redis.call('EXPIRE', KEYS[3], 3600) end
if redis.call('INCR', KEYS[4]) == 1 then redis.call('EXPIRE', KEYS[4], 86400) end

redis.call('SET', KEYS[2], '1', 'EX', tonumber(ARGV[3]))

-- A new code replaces the old one and resets its attempt counter.
redis.call('DEL', KEYS[1])
redis.call('HSET', KEYS[1], 'digest', ARGV[1], 'attempts', 0)
redis.call('EXPIRE', KEYS[1], tonumber(ARGV[2]))

return {1, 0}
