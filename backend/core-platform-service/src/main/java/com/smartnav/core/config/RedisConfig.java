package com.smartnav.core.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

@Configuration
public class RedisConfig {

    /**
     * Atomic Redis Lua sliding-window rate limiter.
     * KEYS[1]: bucket key (e.g. smartnav:v2:rl:sos:1.2.3.4)
     * ARGV[1]: nowMs
     * ARGV[2]: windowMs
     * ARGV[3]: maxRequests
     * ARGV[4]: uniqueMember
     * Returns List: [allowed (1 or 0), retryAfterSeconds]
     */
    private static final String SLIDING_WINDOW_LUA = """
            local key = KEYS[1]
            local now = tonumber(ARGV[1])
            local window = tonumber(ARGV[2])
            local limit = tonumber(ARGV[3])
            local member = ARGV[4]
            local cutoff = now - window

            redis.call('ZREMRANGEBYSCORE', key, '-inf', cutoff)
            local count = redis.call('ZCARD', key)

            if count >= limit then
                local oldest = redis.call('ZRANGE', key, 0, 0, 'WITHSCORES')
                local retryMs = window
                if #oldest >= 2 then
                    retryMs = math.max(1000, (tonumber(oldest[2]) + window) - now)
                end
                return {0, math.ceil(retryMs / 1000)}
            end

            redis.call('ZADD', key, now, member)
            redis.call('PEXPIRE', key, window + 5000)
            return {1, 0}
            """;

    @Bean
    @SuppressWarnings({"unchecked", "rawtypes"})
    public RedisScript<List> slidingWindowRateLimitScript() {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setScriptText(SLIDING_WINDOW_LUA);
        script.setResultType(List.class);
        return script;
    }
}
