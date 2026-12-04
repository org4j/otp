-- Withdraw a code the caller could not deliver, with its note. KEYS: code, note.
-- The send counters and waits stay: a withdrawn code still counts.
redis.call('DEL', KEYS[1], KEYS[2])
return {1, 0}
