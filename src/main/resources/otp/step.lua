-- Keep a step token and its code's note, replacing the subject's last step in the flow.
-- KEYS: step. ARGV: hash of the token, lifetime (ms), the note ('' = none).
redis.call('DEL', KEYS[1])
redis.call('HSET', KEYS[1], 'token', ARGV[1])
if ARGV[3] ~= '' then
  redis.call('HSET', KEYS[1], 'note', ARGV[3])
end
redis.call('PEXPIRE', KEYS[1], ARGV[2])
return {1, 0}
