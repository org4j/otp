-- Keep a step token, replacing the last one. KEYS: step. ARGV: hash of the token, lifetime (ms).
redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
return {1, 0}
