-- Checks a code. Every check counts as an attempt BEFORE comparing, so there is
-- no way to learn the answer without spending one; the code is deleted on
-- success (single use) and on running out of attempts (lockout).
--
-- KEYS[1] code hash   ARGV[1] candidate digest   ARGV[2] max attempts
--
-- Returns {1, remaining} when verified, {0, remaining} when wrong, {-1, 0} when
-- there is no live code (expired, used, never sent, or locked out).

if redis.call('EXISTS', KEYS[1]) == 0 then
  return {-1, 0}
end

local attempts = redis.call('HINCRBY', KEYS[1], 'attempts', 1)
local max = tonumber(ARGV[2])

if attempts > max then
  redis.call('DEL', KEYS[1])
  return {-1, 0}
end

if redis.call('HGET', KEYS[1], 'digest') == ARGV[1] then
  redis.call('DEL', KEYS[1])
  return {1, max - attempts}
end

if attempts >= max then
  redis.call('DEL', KEYS[1])
end
return {0, max - attempts}
