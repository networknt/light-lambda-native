package com.networknt.aws.lambda.handler;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.middleware.audit.AuditMiddleware;
import com.networknt.aws.lambda.handler.middleware.limit.LimitMiddleware;
import com.networknt.aws.lambda.handler.middleware.limit.RateLimiter;
import com.networknt.aws.lambda.handler.middleware.limit.key.AkamaiAddressKeyResolver;
import com.networknt.aws.lambda.handler.middleware.limit.key.JwtHeaderClientIdKeyResolver;
import com.networknt.limit.LimitConfig;
import com.networknt.limit.LimitKey;
import com.networknt.utility.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class NativeResolverTest {
    private LightLambdaExchange exchange() {
        var exchange = new LightLambdaExchange(new LambdaContext("limit"), null);
        var identity = new APIGatewayProxyRequestEvent.RequestIdentity().withSourceIp("192.0.2.1");
        var context = new APIGatewayProxyRequestEvent.ProxyRequestContext().withIdentity(identity);
        exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withPath("/pets").withRequestContext(context));
        return exchange;
    }

    @ParameterizedTest
    @EnumSource(value = LimitKey.class, names = {"CLIENT", "ADDRESS", "USER"})
    void defaultResolversUseLambdaExchange(LimitKey key) throws Exception {
        var config = LimitConfig.load("limit_test");
        config.setKey(key);
        var exchange = exchange();
        exchange.addAttachment(AuditMiddleware.AUDIT_ATTACHMENT_KEY,
                Map.of(Constants.CLIENT_ID_STRING, "client", Constants.USER_ID_STRING, "user"));
        assertTrue(new RateLimiter(config).handleRequest(exchange, key).isAllow());
    }

    @Test
    void customResolverReadsRequestBeforeAResponseExists() throws Exception {
        var exchange = exchange();
        assertNull(new JwtHeaderClientIdKeyResolver().resolve(exchange));
        exchange.getRequest().getHeaders().put("true-client-ip", "192.0.2.2");
        assertEquals("192.0.2.2", new AkamaiAddressKeyResolver().resolve(exchange));
        var config = LimitConfig.load("limit_test");
        config.setKey(LimitKey.ADDRESS);
        config.setAddressKeyResolver(AkamaiAddressKeyResolver.class.getName());
        assertTrue(new RateLimiter(config).handleRequest(exchange, LimitKey.ADDRESS).isAllow());
    }

    @Test
    void invalidResolverFailsDuringInitialization() {
        assertThrows(IllegalStateException.class, () -> new LimitMiddleware("limit-invalid-resolver"));
    }
}
