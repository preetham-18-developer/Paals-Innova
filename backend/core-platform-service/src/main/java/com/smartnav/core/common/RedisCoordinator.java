package com.smartnav.core.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * Coordinates Redis 7 keyspaces defined in docs/architecture/schema.sql:
 * - smartnav:v2:rl:{group}:{subject}         Lua sliding-window rate limiter
 * - smartnav:v2:sos:cooldown:{phone_e164}    60s atomic SOS cooldown (SET NX EX)
 * - smartnav:v2:sos:idemp:{event_id}         24h idempotency fast-path cache
 * - smartnav:v2:ws:ticket:{opaque_token}     30s single-use WebSocket ticket
 * - smartnav:v2:profile:{device_id}          5m profile read-through cache
 * - smartnav:v2:config:public                5m public config cache
 *
 * Degrades gracefully when Redis is unavailable (bounded in-memory rate limit fallback;
 * Postgres UNIQUE constraints keep SOS idempotency authoritative).
 */
@Service
public class RedisCoordinator {

    private static final Logger log = LoggerFactory.getLogger(RedisCoordinator.class);
    private static final String PREFIX = "smartnav:v2:";
    private static final int MAX_LOCAL_RL_BUCKETS = 4096;

    private final ReactiveStringRedisTemplate redis;
    @SuppressWarnings("rawtypes")
    private final RedisScript<List> rateLimitScript;
    private final ConcurrentHashMap<String, Deque<Long>> localFallbackBuckets = new ConcurrentHashMap<>();

    public record RateLimitResult(boolean allowed, long retryAfterSeconds) {}
    public record CooldownResult(boolean acquired, long retryAfterSeconds) {}

    public RedisCoordinator(
            ReactiveStringRedisTemplate redis,
            @Qualifier("slidingWindowRateLimitScript") @SuppressWarnings("rawtypes") RedisScript<List> rateLimitScript
    ) {
        this.redis = redis;
        this.rateLimitScript = rateLimitScript;
    }

    public Mono<RateLimitResult> checkRateLimit(String routeGroup, String subject, int maxRequests, long windowSeconds) {
        String key = PREFIX + "rl:" + routeGroup + ":" + subject;
        long nowMs = System.currentTimeMillis();
        long windowMs = windowSeconds * 1000L;
        String member = nowMs + "-" + UUID.randomUUID();

        return redis.execute(rateLimitScript,
                        List.of(key),
                        List.of(String.valueOf(nowMs), String.valueOf(windowMs), String.valueOf(maxRequests), member))
                .next()
                .map(res -> {
                    long allowed = toLong(res.get(0), 1L);
                    long retryAfter = res.size() > 1 ? toLong(res.get(1), 0L) : 0L;
                    return new RateLimitResult(allowed == 1L, retryAfter);
                })
                .onErrorResume(err -> {
                    log.warn("Redis rate limit fallback engaged for {}: {}", key, err.getMessage());
                    return Mono.just(checkLocalRateLimit(key, maxRequests, windowMs, nowMs));
                });
    }

    private RateLimitResult checkLocalRateLimit(String key, int maxRequests, long windowMs, long nowMs) {
        if (localFallbackBuckets.size() > MAX_LOCAL_RL_BUCKETS) {
            localFallbackBuckets.clear();
        }
        Deque<Long> timestamps = localFallbackBuckets.computeIfAbsent(key, k -> new ConcurrentLinkedDeque<>());
        long cutoff = nowMs - windowMs;
        while (!timestamps.isEmpty() && timestamps.peekFirst() <= cutoff) {
            timestamps.pollFirst();
        }
        if (timestamps.size() >= maxRequests) {
            Long oldest = timestamps.peekFirst();
            long retryMs = oldest == null ? windowMs : Math.max(1000L, (oldest + windowMs) - nowMs);
            return new RateLimitResult(false, (long) Math.ceil(retryMs / 1000.0));
        }
        timestamps.addLast(nowMs);
        return new RateLimitResult(true, 0L);
    }

    public Mono<CooldownResult> acquireSosCooldown(String phoneE164, String eventId, long cooldownSeconds) {
        String key = PREFIX + "sos:cooldown:" + phoneE164;
        Duration ttl = Duration.ofSeconds(Math.max(1L, cooldownSeconds));

        return redis.opsForValue().setIfAbsent(key, eventId, ttl)
                .flatMap(acquired -> {
                    if (Boolean.TRUE.equals(acquired)) {
                        return Mono.just(new CooldownResult(true, 0L));
                    }
                    return redis.getExpire(key)
                            .map(d -> new CooldownResult(false, Math.max(1L, d.toSeconds())))
                            .defaultIfEmpty(new CooldownResult(false, cooldownSeconds));
                })
                .onErrorResume(err -> {
                    log.warn("Redis SOS cooldown check unavailable for {}: {}", phoneE164, err.getMessage());
                    // Fail-open to DB idempotency rather than blocking a real emergency SOS!
                    return Mono.just(new CooldownResult(true, 0L));
                });
    }

    public Mono<Void> releaseSosCooldown(String phoneE164) {
        return redis.delete(PREFIX + "sos:cooldown:" + phoneE164)
                .onErrorResume(err -> Mono.just(0L))
                .then();
    }

    public Mono<String> getIdempotencyRecord(String eventId) {
        return redis.opsForValue().get(PREFIX + "sos:idemp:" + eventId)
                .onErrorResume(err -> Mono.empty());
    }

    public Mono<Void> putIdempotencyRecord(String eventId, String json, long ttlSeconds) {
        return redis.opsForValue().set(PREFIX + "sos:idemp:" + eventId, json, Duration.ofSeconds(ttlSeconds))
                .onErrorResume(err -> Mono.just(false))
                .then();
    }

    public Mono<String> issueWsTicket(String deviceId, String scope, long ttlSeconds) {
        String token = "wst_" + UUID.randomUUID().toString().replace("-", "");
        String value = "{\"deviceId\":\"" + escapeJson(deviceId) + "\",\"scope\":\"" + escapeJson(scope) + "\"}";
        return redis.opsForValue().set(PREFIX + "ws:ticket:" + token, value, Duration.ofSeconds(Math.max(5L, ttlSeconds)))
                .thenReturn(token);
    }

    public Mono<String> consumeWsTicket(String token) {
        return redis.opsForValue().getAndDelete(PREFIX + "ws:ticket:" + token)
                .onErrorResume(err -> Mono.empty());
    }

    public Mono<String> getCachedProfile(String deviceId) {
        return redis.opsForValue().get(PREFIX + "profile:" + deviceId)
                .onErrorResume(err -> Mono.empty());
    }

    public Mono<Void> cacheProfile(String deviceId, String json, long ttlSeconds) {
        return redis.opsForValue().set(PREFIX + "profile:" + deviceId, json, Duration.ofSeconds(ttlSeconds))
                .onErrorResume(err -> Mono.just(false))
                .then();
    }

    public Mono<Void> evictProfile(String deviceId) {
        return redis.delete(PREFIX + "profile:" + deviceId)
                .onErrorResume(err -> Mono.just(0L))
                .then();
    }

    public Mono<String> getCachedConfig() {
        return redis.opsForValue().get(PREFIX + "config:public")
                .onErrorResume(err -> Mono.empty());
    }

    public Mono<Void> cacheConfig(String json, long ttlSeconds) {
        return redis.opsForValue().set(PREFIX + "config:public", json, Duration.ofSeconds(ttlSeconds))
                .onErrorResume(err -> Mono.just(false))
                .then();
    }

    public Mono<Boolean> ping() {
        return redis.getConnectionFactory().getReactiveConnection()
                .ping()
                .map("PONG"::equalsIgnoreCase)
                .timeout(Duration.ofMillis(200))
                .onErrorReturn(false);
    }

    private static long toLong(Object val, long fallback) {
        if (val instanceof Number n) return n.longValue();
        if (val instanceof String s) {
            try { return Long.parseLong(s); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    private static String escapeJson(String input) {
        if (input == null) return "";
        return input.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
