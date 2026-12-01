-- Whether a device or network address may get another code; counts nothing. KEYS: sends, last.
-- ARGV: max sends. Returns {0, 0} = may, {-1, ms} = send limit, {-2, ms} = too early.
local wait = redis.call('PTTL', KEYS[2])
if wait > 0 then
  return {-2, wait}
end
if tonumber(redis.call('GET', KEYS[1]) or '0') >= tonumber(ARGV[1]) then
  return {-1, redis.call('PTTL', KEYS[1])}
end
return {0, 0}
