-- Redis ZSET 滑动窗口原子限流脚本（多实例共享配额，消除固定窗口临界突刺）
-- KEYS[1]=限流键  ARGV[1]=阈值  ARGV[2]=窗口毫秒  ARGV[3]=当前时间戳毫秒  ARGV[4]=请求唯一标识
-- 返回 1=放行 0=超限拒绝
local limit = tonumber(ARGV[1])
local windowMs = tonumber(ARGV[2])
local nowMs = tonumber(ARGV[3])
local member = ARGV[4]

redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, nowMs - windowMs)
local count = redis.call('ZCARD', KEYS[1])
if count >= limit then
  redis.call('PEXPIRE', KEYS[1], windowMs)
  return 0
end
redis.call('ZADD', KEYS[1], nowMs, member)
redis.call('PEXPIRE', KEYS[1], windowMs)
return 1
