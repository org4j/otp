-- Check a code atomically, so a code can never be used twice, even by two requests at the same moment.
-- KEYS: code, attempts, note. ARGV: max attempts, send window (ms), hash of the code to check,
-- lockout (ms, 0 = until the send window ends).
-- Returns {1, 0, note} or {1, 0} = right, {0, 0} = expired, never sent or unreadable, {-1, 0} = wrong,
-- {-2, ms until it lifts} = already locked, {-3, ms until it lifts} = wrong, and now locked.
-- Attempts count across codes, until a right code clears them.
local max = tonumber(ARGV[1])
local attempts = tonumber(redis.call('GET', KEYS[2]) or '0')
if attempts >= max then
  return {-2, redis.call('PTTL', KEYS[2])}
end
local stored = redis.pcall('GET', KEYS[1])
local given = ARGV[3]
if type(stored) ~= 'string' or #stored ~= #given or not stored:match('^%x+$') then
  return {0, 0}
end
local diff = 0
for i = 1, #given do
  diff = bit.bor(diff, bit.bxor(stored:byte(i), given:byte(i)))
end
if diff == 0 then
  local note = redis.pcall('GET', KEYS[3])
  redis.call('DEL', KEYS[1], KEYS[2], KEYS[3])
  if type(note) == 'string' then
    return {1, 0, note}
  end
  return {1, 0}
end
attempts = redis.call('INCR', KEYS[2])
local lockout = tonumber(ARGV[4])
if lockout > 0 then
  redis.call('PEXPIRE', KEYS[2], lockout)
elseif attempts == 1 then
  redis.call('PEXPIRE', KEYS[2], ARGV[2])
end
if attempts >= max then
  return {-3, redis.call('PTTL', KEYS[2])}
end
return {-1, 0}
