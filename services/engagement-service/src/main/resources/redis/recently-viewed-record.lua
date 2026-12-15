-- Records one view in a viewer's recently-viewed trail.
--
-- KEYS[1] trail (sorted set: member = listing id, score = viewed-at epoch ms)
-- ARGV[1] listing id
-- ARGV[2] viewed-at epoch millis
-- ARGV[3] max entries to keep
-- ARGV[4] ttl seconds
--
-- GT: a redelivered or late older view never demotes a newer one, so the trail
-- is right whatever order the events arrive in. One script so the add, the trim
-- and the expiry cannot interleave with another view of the same trail.
redis.call('ZADD', KEYS[1], 'GT', ARGV[2], ARGV[1])
redis.call('ZREMRANGEBYRANK', KEYS[1], 0, -(tonumber(ARGV[3]) + 1))
redis.call('EXPIRE', KEYS[1], tonumber(ARGV[4]))
return 1
