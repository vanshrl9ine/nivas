-- Undoes an issue whose code never left the building (delivery failed).
--
-- A code nobody received must not cost the user anything: not the cooldown,
-- not a place in the hourly or daily quota. One script, for the same reason
-- issuing is one script.
--
-- KEYS[1] code hash      KEYS[2] cooldown key
-- KEYS[3] hourly quota   KEYS[4] daily quota
-- ARGV[1] the digest of the code that failed to send
--
-- The code is removed only if it is still the one we issued; anything newer is
-- left alone. A quota counter is decremented only while it still has a TTL: if
-- its window has already ended the key is gone, and a DECR would create a new
-- counter at -1 with no expiry, which would quietly grant an extra code forever.

if redis.call('HGET', KEYS[1], 'digest') == ARGV[1] then
  redis.call('DEL', KEYS[1])
end
redis.call('DEL', KEYS[2])

for i = 3, 4 do
  if redis.call('TTL', KEYS[i]) > 0 and tonumber(redis.call('GET', KEYS[i]) or '0') > 0 then
    redis.call('DECR', KEYS[i])
  end
end

return {1}
