-- Spend a flow token once. KEYS: flow-token. ARGV: hash of the token to spend.
-- Returns {1, 0, note} or {1, 0} = spent, {0, 0} = missing, spent, unreadable or another token.
local stored = redis.pcall('HGET', KEYS[1], 'token')
local given = ARGV[1]
if type(stored) ~= 'string' or #stored ~= #given then
  return {0, 0}
end
local diff = 0
for i = 1, #given do
  diff = bit.bor(diff, bit.bxor(stored:byte(i), given:byte(i)))
end
if diff ~= 0 then
  return {0, 0}
end
local note = redis.call('HGET', KEYS[1], 'note')
redis.call('DEL', KEYS[1])
if note then
  return {1, 0, note}
end
return {1, 0}
