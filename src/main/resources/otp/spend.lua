-- Spend a step token once. KEYS: step. ARGV: hash of the token to spend.
-- Returns {1, 0} = spent, {0, 0} = missing, spent, unreadable or another token.
local stored = redis.pcall('GET', KEYS[1])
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
redis.call('DEL', KEYS[1])
return {1, 0}
