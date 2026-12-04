-- Issue a code atomically. KEYS: sends, code, attempts, last, note.
-- ARGV: max sends, send window (ms), code hash, code lifetime (ms), max attempts, resend after (ms),
-- the code's note ('' = none), then pairs of (nth code, wait in ms after it) from send-waits.
-- Returns {sends, 0} on success, or {refusal, ms until it lifts}: -1 = send limit, -2 = too early
-- after the last code, -3 = locked by too many wrong codes. A new code never resets the attempts, so
-- a lockout lasts until it lifts.
local attempts = tonumber(redis.call('GET', KEYS[3]) or '0')
if attempts >= tonumber(ARGV[5]) then
  return {-3, redis.call('PTTL', KEYS[3])}
end
local wait = redis.call('PTTL', KEYS[4])
if wait > 0 then
  return {-2, wait}
end
local sends = redis.call('INCR', KEYS[1])
if sends == 1 then
  redis.call('PEXPIRE', KEYS[1], ARGV[2])
end
if sends > tonumber(ARGV[1]) then
  return {-1, redis.call('PTTL', KEYS[1])}
end
redis.call('SET', KEYS[2], ARGV[3], 'PX', ARGV[4])
if ARGV[7] == '' then
  redis.call('DEL', KEYS[5])
else
  redis.call('SET', KEYS[5], ARGV[7], 'PX', ARGV[4])
end
local cooldown = tonumber(ARGV[6])
for i = 8, #ARGV, 2 do
  if sends >= tonumber(ARGV[i]) then
    cooldown = math.max(cooldown, tonumber(ARGV[i + 1]))
  end
end
if cooldown > 0 then
  redis.call('SET', KEYS[4], '1', 'PX', cooldown)
end
return {sends, 0}
