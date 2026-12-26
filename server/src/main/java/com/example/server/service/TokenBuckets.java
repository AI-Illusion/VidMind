package com.example.server.service;

import java.util.List;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

public final class TokenBuckets {
  private TokenBuckets() {}

  private static final DefaultRedisScript<Long> SCRIPT =
      new DefaultRedisScript<>(
          """
 local t=redis.call('TIME')
 local now=t[1]*1000+math.floor(t[2]/1000)
 local remaining={}
 for i,key in ipairs(KEYS) do
   local cap=tonumber(ARGV[i])
   local data=redis.call('HMGET',key,'tokens','at')
   local tokens=tonumber(data[1]) or cap
   local elapsed=math.max(0,now-(tonumber(data[2]) or now))
   remaining[i]=math.min(cap,tokens+elapsed*cap/60000)-1
   if remaining[i]<0 then return 0 end
 end
 for i,key in ipairs(KEYS) do
   redis.call('HSET',key,'tokens',remaining[i],'at',now)
   redis.call('PEXPIRE',key,120000)
 end
 return 1
 """,
          Long.class);

  public static boolean take(StringRedisTemplate redis, List<String> keys, String... capacities) {
    return Long.valueOf(1).equals(redis.execute(SCRIPT, keys, (Object[]) capacities));
  }
}
