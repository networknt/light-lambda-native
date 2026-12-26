package com.networknt.aws.lambda.handler;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.chain.Chain;
import com.networknt.aws.lambda.handler.middleware.audit.AuditMiddleware;
import com.networknt.aws.lambda.handler.middleware.limit.LimitMiddleware;
import com.networknt.aws.lambda.handler.middleware.limit.RateLimiter;
import com.networknt.limit.LimitConfig;
import com.networknt.limit.LimitKey;
import com.networknt.limit.LimitQuota;
import com.networknt.utility.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class RateLimitEnforcementTest {
    private LightLambdaExchange exchange(String id) {
        var exchange = new LightLambdaExchange(new LambdaContext("limit"), null);
        var identity = new APIGatewayProxyRequestEvent.RequestIdentity().withSourceIp(id);
        var context = new APIGatewayProxyRequestEvent.ProxyRequestContext().withIdentity(identity);
        exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withPath("/pets").withRequestContext(context));
        exchange.addAttachment(AuditMiddleware.AUDIT_ATTACHMENT_KEY,
                Map.of(Constants.CLIENT_ID_STRING, id, Constants.USER_ID_STRING, id));
        return exchange;
    }

    @ParameterizedTest
    @EnumSource(value = LimitKey.class, names = {"ADDRESS", "CLIENT", "USER"})
    void defaultCountersPersistAcrossRequestsAndAreIndependentPerKey(LimitKey key) throws Exception {
        var config = LimitConfig.load("limit_test");
        config.setKey(key);
        config.setRateLimit(List.of(new LimitQuota(2, TimeUnit.MINUTES)));
        var limiter = new RateLimiter(config);
        assertTrue(limiter.handleRequest(exchange("192.0.2.1"), key).isAllow());
        assertTrue(limiter.handleRequest(exchange("192.0.2.1"), key).isAllow());
        assertFalse(limiter.handleRequest(exchange("192.0.2.1"), key).isAllow());
        assertTrue(limiter.handleRequest(exchange("192.0.2.2"), key).isAllow());
    }

    @ParameterizedTest
    @EnumSource(value = LimitKey.class, names = {"SERVER", "ADDRESS", "CLIENT", "USER"})
    void laterQuotaCanRejectARequest(LimitKey key) throws Exception {
        var config = LimitConfig.load("limit_test");
        config.setKey(key);
        config.setRateLimit(List.of(new LimitQuota(10, TimeUnit.MINUTES), new LimitQuota(1, TimeUnit.DAYS)));
        var limiter = new RateLimiter(config);
        assertTrue(limiter.handleRequest(exchange("192.0.2.1"), key).isAllow());
        var rejected = limiter.handleRequest(exchange("192.0.2.1"), key);
        assertFalse(rejected.isAllow());
        assertEquals("1/DAYS", rejected.getHeaders().get(Constants.RATELIMIT_LIMIT));
        assertEquals("0", rejected.getHeaders().get(Constants.RATELIMIT_REMAINING));
    }

    @Test
    void disabledLimiterDoesNotInstantiateResolver() {
        assertFalse(new LimitMiddleware("limit-disabled-invalid").isEnabled());
    }

    @Test
    void missingClientIdentityPreservesFrameworkStatus() {
        var chain = new Chain();
        chain.addChainable(new LimitMiddleware("limit-client-missing"));
        chain.setFinalized(true);
        var exchange = new LightLambdaExchange(new LambdaContext("limit"), chain);
        exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withPath("/pets"));
        exchange.executeChain();
        var response = exchange.getFinalizedResponse(false);
        assertEquals(400, response.getStatusCode());
        assertTrue(response.getBody().contains("ERR10073"));
    }
}
