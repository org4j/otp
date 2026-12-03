-- Count a code sent to a device or network address. KEYS: sends, last.
-- ARGV: send window (ms), resend after (ms), then pairs of (nth code, wait in ms after it).
local sends = redis.call('INCR', KEYS[1])
if sends == 1 then
  redis.call('PEXPIRE', KEYS[1], ARGV[1])
end
local cooldown = tonumber(ARGV[2])
for i = 3, #ARGV, 2 do
  if sends >= tonumber(ARGV[i]) then
    cooldown = math.max(cooldown, tonumber(ARGV[i + 1]))
  end
end
if cooldown > 0 then
  redis.call('SET', KEYS[2], '1', 'PX', cooldown)
end
return {sends, 0}
