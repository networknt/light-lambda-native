package com.networknt.aws.lambda.handler.middleware.limit;

import com.networknt.limit.LimitConfig;
import com.networknt.limit.LimitKey;
import com.networknt.limit.LimitQuota;
import com.networknt.limit.RateLimitSet;
import com.networknt.utility.Constants;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;

class RateLimitWindowTest {
    private final LimitConfig config = LimitConfig.load("limit_test");
    private final AtomicLong now = new AtomicLong(100);

    @Test
    void rejectedRequestsDoNotConsumeLongerQuotas() throws Exception {
        config.setRateLimit(List.of(new LimitQuota(2, MINUTES), new LimitQuota(1, SECONDS)));
        var limiter = new RateLimiter(config, now::get);
        assertTrue(limiter.isAllowByServer("/a").isAllow());
        assertFalse(limiter.isAllowByServer("/b").isAllow());
        now.incrementAndGet();
        assertTrue(limiter.isAllowByServer("/b").isAllow());
        now.incrementAndGet();
        var rejected = limiter.isAllowByServer("/a");
        assertFalse(rejected.isAllow());
        assertEquals("58s", rejected.getHeaders().get(Constants.RATELIMIT_RESET));
        now.set(160);
        assertTrue(limiter.isAllowByServer("/a").isAllow());
        assertFalse(limiter.isAllowByServer("/a").isAllow());
    }

    @Test
    void concurrentRequestsCannotExceedQuotaOrDoubleCountRepeatedUnits() throws Exception {
        config.setRateLimit(List.of(new LimitQuota(12, MINUTES), new LimitQuota(8, MINUTES)));
        var limiter = new RateLimiter(config, now::get);
        long accepted = IntStream.range(0, 100).parallel()
                .filter(i -> limiter.isAllowByServer("/pets").isAllow()).count();
        assertEquals(8, accepted);
        now.addAndGet(60);
        assertTrue(limiter.isAllowByServer("/pets").isAllow());
    }

    @Test
    void configuredServerPrefixesHaveSeparateCounters() throws Exception {
        config.setServer(Map.of("/admin", new LimitQuota(1, MINUTES)));
        var limiter = new RateLimiter(config, now::get);
        assertTrue(limiter.isAllowByServer("/admin/a").isAllow());
        assertFalse(limiter.isAllowByServer("/admin/b").isAllow());
        assertTrue(limiter.isAllowByServer("/pets").isAllow());
    }

    @Test
    void pathOverridePrecedesClientOverrideAndDefault() throws Exception {
        config.setKey(LimitKey.CLIENT);
        var overrides = new RateLimitSet();
        overrides.addDirectMap("client", List.of(new LimitQuota(2, MINUTES)));
        overrides.addDirectMap("client" + LimitConfig.SEPARATE_KEY + "/pets", List.of(new LimitQuota(1, MINUTES)));
        config.setClient(overrides);
        var limiter = new RateLimiter(config, now::get);
        assertTrue(limiter.isAllowDirect("client", "/pets", "client").isAllow());
        assertFalse(limiter.isAllowDirect("client", "/pets", "client").isAllow());
        assertTrue(limiter.isAllowDirect("client", "/a", "client").isAllow());
        assertTrue(limiter.isAllowDirect("client", "/b", "client").isAllow());
        assertFalse(limiter.isAllowDirect("client", "/c", "client").isAllow());
    }
}
