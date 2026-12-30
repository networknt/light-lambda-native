package com.networknt.aws.lambda.handler.middleware.security;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.Handler;
import com.networknt.aws.lambda.handler.LambdaHandler;
import com.networknt.aws.lambda.handler.chain.Chain;
import com.networknt.client.oauth.TokenInfo;
import com.networknt.monad.Result;
import com.networknt.monad.Success;
import com.networknt.security.JwtVerifier;
import com.networknt.security.SecurityConfig;
import com.networknt.security.SwtVerifier;
import com.networknt.status.Status;
import org.jose4j.jwt.JwtClaims;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class UnifiedSecurityPolicyTest {
    private static final String BASIC = "Basic " + Base64.getEncoder()
            .encodeToString("test:fixture".getBytes(StandardCharsets.UTF_8));
    private static final String JWT = "Bearer eyJ.fixture.token";
    private static final String SWT = "Bearer opaque-fixture";
    private final Map<String, LambdaHandler> handlers = Handler.getHandlers();
    private final Map<String, LambdaHandler> saved = new HashMap<>(handlers);
    private boolean called;

    @BeforeEach
    void registerHandlers() {
        handlers.put("basic", new BasicAuthMiddleware("unified-basic"));
        handlers.put("apikey", new ApiKeyMiddleware("apikey-missing-headers"));
        var config = SecurityConfig.load("unified-bearer");
        handlers.put("jwt", new JwtVerifyMiddleware(config, new JwtVerifier(config) {
            @Override
            public JwtClaims verifyJwt(String token, boolean ignoreExpiry, boolean isToken, String prefix,
                                       String path, List<String> services) {
                assertEquals(UnifiedSecurityPolicyTest.JWT, "Bearer " + token);
                return new JwtClaims();
            }
        }));
        handlers.put("swt", new SwtVerifyMiddleware(config, new SwtVerifier(config) {
            @Override
            public Result<TokenInfo> verifySwt(String token, String path, List<String> services,
                                               String clientId, String clientSecret) {
                assertEquals(UnifiedSecurityPolicyTest.SWT, "Bearer " + token);
                return Success.of(new TokenInfo());
            }
        }));
    }

    @AfterEach
    void restoreHandlers() {
        handlers.clear();
        handlers.putAll(saved);
    }

    private APIGatewayProxyResponseEvent run(String path, String authorization) {
        var chain = new Chain();
        chain.addChainable(new UnifiedSecurityMiddleware("unified-security-policy"));
        chain.addChainable(new LambdaHandler() {
            public boolean isEnabled() { return true; }

            public Status execute(LightLambdaExchange exchange) {
                called = true;
                exchange.getFinalizedRequest(false);
                exchange.setInitialResponse(new APIGatewayProxyResponseEvent().withStatusCode(200));
                return successMiddlewareStatus();
            }
        });
        chain.setFinalized(true);
        var exchange = new LightLambdaExchange(new LambdaContext("auth-policy"), chain);
        var headers = new HashMap<String, String>();
        if (authorization != null) headers.put("Authorization", authorization);
        if (path.startsWith("/test1")) headers.put("X-ApiKey", "test-only");
        exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withPath(path).withHeaders(headers));
        exchange.executeChain();
        return exchange.getFinalizedResponse(false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"enabled", "disabled", "missing"})
    void basicIsRejectedOnJwtOnlyPathBeforeHandlerLookup(String registration) {
        if (registration.equals("disabled")) handlers.put("basic", new BasicAuthMiddleware("unified-disabled"));
        if (registration.equals("missing")) handlers.remove("basic");
        var response = run("/jwt", BASIC);
        assertFalse(called);
        assertEquals(401, response.getStatusCode());
        assertTrue(response.getBody().contains("ERR12003"));
        assertFalse(response.getBody().contains(BASIC));
    }

    @Test
    void bearerIsRejectedOnBasicOnlyPath() {
        var response = run("/basic", SWT);
        assertFalse(called);
        assertEquals(401, response.getStatusCode());
        assertTrue(response.getBody().contains("ERR12003"));
    }

    @ParameterizedTest
    @CsvSource({"basic,/basic", "jwt,/jwt", "swt,/swt", "apikey,/test1", "jwt,/both", "swt,/both"})
    void disabledHandlerStopsChain(String alias, String path) {
        handlers.put(alias, switch (alias) {
            case "basic" -> new BasicAuthMiddleware("unified-disabled");
            case "jwt" -> new JwtVerifyMiddleware("unified-disabled");
            case "swt" -> new SwtVerifyMiddleware("unified-disabled");
            default -> new ApiKeyMiddleware("unified-disabled");
        });
        assertFalse(handlers.get(alias).isEnabled());
        var response = run(path, authorization(alias));
        assertFalse(called);
        assertEquals(500, response.getStatusCode());
        assertTrue(response.getBody().contains("ERR10101"), response.getBody());
    }

    @Test
    void disabledMiddlewareUsesCatalogStatus() {
        Status status = handlers.get("jwt").disabledMiddlewareStatus();
        assertEquals("ERR14001", status.getCode());
        assertEquals(500, status.getStatusCode());
    }

    @Test
    void apiKeyCannotReplaceAuthorizationOnMixedPrefix() {
        var response = run("/test1/mixed", null);
        assertFalse(called);
        assertTrue(response.getBody().contains("ERR10002"));
    }

    @Test
    void mixedPrefixUsesAuthorizationWithoutInvokingApiKeyHandler() {
        handlers.remove("apikey");
        assertEquals(200, run("/test1/mixed", JWT).getStatusCode());
        assertTrue(called);
    }

    @ParameterizedTest
    @CsvSource({
            "/jwt,Basic private-value,BASIC,ERR12003",
            "/jwt,PrivateScheme private-value,UNKNOWN,ERR12003",
            "/basic,Bearer private-value,BEARER,ERR12003",
            "/jwt,,MISSING,ERR10002"
    })
    void rejectionLogsPolicyAndSchemeWithoutCredentials(String prefix, String header, String scheme, String code) {
        var logger = (Logger) LoggerFactory.getLogger(UnifiedSecurityMiddleware.class);
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            assertTrue(run(prefix + "/resource", header).getBody().contains(code));
            var messages = logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertTrue(messages.stream().anyMatch(message -> message.contains("prefix=" + prefix + " ")
                    && message.contains("scheme=" + scheme) && message.contains(code)), messages::toString);
            assertFalse(messages.stream().anyMatch(message -> message.contains("private-value")
                    || message.contains("PrivateScheme") || message.contains("/resource")));
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    private static String authorization(String alias) {
        return switch (alias) {
            case "basic" -> BASIC;
            case "jwt" -> JWT;
            case "swt" -> SWT;
            default -> null;
        };
    }

    @ParameterizedTest
    @ValueSource(strings = {"basic", "jwt", "swt", "test1", "jwt/public"})
    void allowedRequestsReachBackend(String path) {
        var response = run("/" + path, authorization(path));
        assertEquals(200, response.getStatusCode(), response.getBody());
        assertTrue(called);
    }

    @ParameterizedTest
    @ValueSource(strings = {"jwt", "swt"})
    void selectsMatchingBearerHandlerWhenBothAreAllowed(String alias) {
        var response = run("/both", authorization(alias));
        assertEquals(200, response.getStatusCode(), response.getBody());
        assertTrue(called);
    }

    @Test
    void missingRequiredHandlerStopsChain() {
        handlers.remove("jwt");
        var response = run("/jwt", JWT);
        assertFalse(called);
        assertEquals(500, response.getStatusCode());
        assertTrue(response.getBody().contains("ERR10101"));
    }

    @Test
    void prefixWithoutAnyAllowedMethodIsNotAnonymous() {
        var response = run("/empty", null);
        assertFalse(called);
        assertTrue(response.getBody().contains("ERR10078"));
    }
}
