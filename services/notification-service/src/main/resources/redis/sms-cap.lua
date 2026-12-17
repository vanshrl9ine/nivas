-- Takes one SMS from the caps, or refuses with the reason and how long to wait.
-- One script so two sends to the same number cannot both squeeze under a limit.
--
-- KEYS[1] destination hourly   KEYS[2] destination daily   KEYS[3] platform daily
-- ARGV[1] hourly limit         ARGV[2] daily limit         ARGV[3] platform cap
--
-- Windows start at the first send (no burst at the top of the hour).
-- Returns {1, 'ok', 0} or {0, reason, retry_after_seconds}.

local hourly = tonumber(redis.call('GET', KEYS[1]) or '0')
if hourly >= tonumber(ARGV[1]) then
  return {0, 'destination_hourly', math.max(redis.call('TTL', KEYS[1]), 1)}
end
local daily = tonumber(redis.call('GET', KEYS[2]) or '0')
if daily >= tonumber(ARGV[2]) then
  return {0, 'destination_daily', math.max(redis.call('TTL', KEYS[2]), 1)}
end
local platform = tonumber(redis.call('GET', KEYS[3]) or '0')
if platform >= tonumber(ARGV[3]) then
  return {0, 'platform_daily', math.max(redis.call('TTL', KEYS[3]), 1)}
end

if redis.call('INCR', KEYS[1]) == 1 then redis.call('EXPIRE', KEYS[1], 3600) end
if redis.call('INCR', KEYS[2]) == 1 then redis.call('EXPIRE', KEYS[2], 86400) end
if redis.call('INCR', KEYS[3]) == 1 then redis.call('EXPIRE', KEYS[3], 86400) end
return {1, 'ok', 0}
