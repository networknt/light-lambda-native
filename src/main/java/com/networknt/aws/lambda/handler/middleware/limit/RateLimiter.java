package com.networknt.aws.lambda.handler.middleware.limit;

import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.middleware.limit.key.JwtClientIdKeyResolver;
import com.networknt.aws.lambda.handler.middleware.limit.key.JwtUserIdKeyResolver;
import com.networknt.aws.lambda.handler.middleware.limit.key.KeyResolver;
import com.networknt.aws.lambda.handler.middleware.limit.key.RemoteAddressKeyResolver;
import com.networknt.exception.FrameworkException;
import com.networknt.limit.LimitConfig;
import com.networknt.limit.LimitKey;
import com.networknt.limit.LimitQuota;
import com.networknt.limit.RateLimitResponse;
import com.networknt.status.Status;
import com.networknt.utility.Constants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 *  Rate limit logic for native lambda. The config will define in the limit.yml config file.
 *
 * By default, Rate limit will handle on the server(service) level. But framework support client
 * and address level limitation
 *
 * @author Gavin Chen
 */
public class RateLimiter {
    private static final String LIMIT_KEY_NOT_FOUND = "ERR10073";
    protected LimitConfig config;

    private final LongSupplier epochSecond;
    private final Map<CounterKey, Counters> counters = new HashMap<>();
    private long nextCleanup;

    private record CounterKey(String identity, String path) {}

    private static final class Counters {
        final Map<TimeUnit, Window> windows = new EnumMap<>(TimeUnit.class);
        long expiresAt;
    }

    private static final class Window {
        final NavigableMap<Long, Long> buckets = new TreeMap<>();
        long count;

        void expire(long cutoff) {
            while (!buckets.isEmpty() && buckets.firstKey() <= cutoff) {
                count -= buckets.pollFirstEntry().getValue();
            }
        }

        void record(long now) {
            buckets.merge(now, 1L, Long::sum);
            count++;
        }
    }

    private static final Logger logger = LoggerFactory.getLogger(RateLimiter.class);
    static final String ADDRESS_TYPE = "address";
    static final String CLIENT_TYPE = "client";
    static final String USER_TYPE = "user";

    private KeyResolver clientIdKeyResolver;
    private KeyResolver addressKeyResolver;
    private KeyResolver userIdKeyResolver;


    /**
     * Load config and initial model by Rate limit key.
     * @param config LimitConfig object
     * @throws Exception runtime exception
     */
    public RateLimiter(LimitConfig config) throws Exception {
        this(config, () -> Instant.now().getEpochSecond());
    }

    RateLimiter(LimitConfig config, LongSupplier epochSecond) throws ReflectiveOperationException {
        this.config = config;
        this.epochSecond = epochSecond;
        if (LimitKey.ADDRESS.equals(config.getKey())) {
            addressKeyResolver = resolver(config.getAddressKeyResolver(), RemoteAddressKeyResolver.class);
        } else if (LimitKey.CLIENT.equals(config.getKey())) {
            clientIdKeyResolver = resolver(config.getClientIdKeyResolver(), JwtClientIdKeyResolver.class);
        } else if (LimitKey.USER.equals(config.getKey())) {
            userIdKeyResolver = resolver(config.getUserIdKeyResolver(), JwtUserIdKeyResolver.class);
        }
    }

    private static KeyResolver resolver(String configured, Class<? extends KeyResolver> fallback)
            throws ReflectiveOperationException {
        // LimitConfig supplies light-4j defaults whose resolvers expect an Undertow exchange.
        if (configured == null || ("com.networknt.limit.key." + fallback.getSimpleName()).equals(configured)) {
            return fallback.getDeclaredConstructor().newInstance();
        }
        return Class.forName(configured).asSubclass(KeyResolver.class).getDeclaredConstructor().newInstance();
    }

    public RateLimitResponse handleRequest(final LightLambdaExchange exchange, LimitKey limitKey) {
        if (LimitKey.ADDRESS.equals(limitKey)) {
            String address = addressKeyResolver.resolve(exchange);
            if(address == null) {
                logger.error("Failed to resolve the address with the address resolver " + addressKeyResolver.getClass().getPackageName());
                Status status = new Status(LIMIT_KEY_NOT_FOUND, LimitKey.ADDRESS, addressKeyResolver.toString());
                throw new FrameworkException(status);
            }
            String path = exchange.getRequest().getPath();
            return isAllowDirect(address, path, ADDRESS_TYPE);
        } else if (LimitKey.CLIENT.equals(limitKey)) {
            String clientId = clientIdKeyResolver.resolve(exchange);
            if(clientId == null) {
                logger.error("Failed to resolve the clientId with the clientId resolver " + clientIdKeyResolver.getClass().getPackageName()  + ". You must put the limit handler after the security handler in the request/response chain.");
                Status status = new Status(LIMIT_KEY_NOT_FOUND, LimitKey.CLIENT, clientIdKeyResolver.getClass().getPackageName());
                throw new FrameworkException(status);
            }
            String path = exchange.getRequest().getPath();
            return isAllowDirect(clientId, path, CLIENT_TYPE);
        } else if (LimitKey.USER.equals(limitKey)) {
            String userId = userIdKeyResolver.resolve(exchange);
            if(userId == null) {
                logger.error("Failed to resolve the userId with the userId resolver " + userIdKeyResolver.getClass().getPackageName()  + ". You must put the limit handler after the security handler in the request/response chain.");
                Status status = new Status(LIMIT_KEY_NOT_FOUND, LimitKey.USER, userIdKeyResolver.getClass().getPackageName());
                throw new FrameworkException(status);
            }
            String path = exchange.getRequest().getPath();
            return isAllowDirect(userId, path, USER_TYPE);
        } else  {
            //By default, the key is server
            String path = exchange.getRequest().getPath();
            return isAllowByServer(path);
        }
    }

    /**
     * Handle logic for direct rate limit setting for address, client and user.
     * Use the type for differential the address/client/user
     * @param directKey direct key
     * @param path String
     * @param type String
     * @return RateLimitResponse response
     */
    protected RateLimitResponse isAllowDirect(String directKey, String path, String type) {
        var limits = ADDRESS_TYPE.equalsIgnoreCase(type) ? config.getAddress()
                : CLIENT_TYPE.equalsIgnoreCase(type) ? config.getClient() : config.getUser();
        if (limits != null && limits.getDirectMaps() != null) {
            var overrides = limits.getDirectMaps();
            var pathQuotas = overrides.get(directKey + LimitConfig.SEPARATE_KEY + path);
            if (pathQuotas != null) {
                return applyQuotas(new CounterKey(directKey, path), pathQuotas);
            }
            var keyQuotas = overrides.get(directKey);
            if (keyQuotas != null) {
                return applyQuotas(new CounterKey(directKey, null), keyQuotas);
            }
        }
        return applyQuotas(new CounterKey(directKey, null), config.getRateLimit());
    }

    public RateLimitResponse isAllowByServer(String path) {
        if (config.getServer() != null) {
            for (var entry : config.getServer().entrySet()) {
                if (path.startsWith(entry.getKey())) {
                    return applyQuotas(new CounterKey(null, entry.getKey()), List.of(entry.getValue()));
                }
            }
        }
        // Unmatched paths share the server default.
        return applyQuotas(new CounterKey(null, null), config.getRateLimit());
    }

    // Check and charge all windows atomically. A rejected request consumes no quota.
    private synchronized RateLimitResponse applyQuotas(CounterKey key, List<LimitQuota> quotas) {
        long now = epochSecond.getAsLong();
        if (now >= nextCleanup) {
            counters.values().removeIf(value -> value.expiresAt <= now);
            nextCleanup = now + TimeUnit.MINUTES.toSeconds(1);
        }
        Counters current = counters.computeIfAbsent(key, ignored -> new Counters());
        for (LimitQuota quota : quotas) {
            TimeUnit unit = quota.getUnit();
            long seconds = unit.toSeconds(1);
            Window window = current.windows.computeIfAbsent(unit, ignored -> new Window());
            window.expire(now - seconds);
            if (window.count >= quota.getValue()) {
                long reset = window.buckets.isEmpty() ? seconds : window.buckets.firstKey() + seconds - now;
                return new RateLimitResponse(false, buildHeaders(window.count, quota, reset + "s"));
            }
        }
        // Multiple limits for the same unit share one count.
        current.windows.forEach((unit, window) -> {
            window.record(now);
            current.expiresAt = Math.max(current.expiresAt, now + unit.toSeconds(1));
        });
        return new RateLimitResponse(true, null);
    }

    private Map<String, String> buildHeaders(Long countInOverallTime, LimitQuota limitQuota, String reset) {
        Map<String, String> headers = new HashMap<>();
        headers.put(Constants.RATELIMIT_LIMIT, limitQuota.getValue() + "/" + limitQuota.getUnit());
        headers.put(Constants.RATELIMIT_REMAINING, String.valueOf(limitQuota.getValue() - countInOverallTime));
        if (reset!=null) {
            headers.put(Constants.RATELIMIT_RESET, reset);
        }

        return headers;
    }
}
