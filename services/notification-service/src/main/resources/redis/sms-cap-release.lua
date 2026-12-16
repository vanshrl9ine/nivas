-- Gives back what sms-cap.lua took, for a message the provider never accepted.
-- A counter is decremented only while its window is still open: a DECR on an
-- expired key would create a counter at -1 with no expiry, a free SMS forever.
--
-- KEYS[1..3] as in sms-cap.lua

for i = 1, 3 do
  if redis.call('TTL', KEYS[i]) > 0 and tonumber(redis.call('GET', KEYS[i]) or '0') > 0 then
    redis.call('DECR', KEYS[i])
  end
end
return {1}
