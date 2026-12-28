package com.networknt.aws.lambda.handler.middleware.security;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.app.LambdaApp;
import com.networknt.aws.lambda.app.LambdaStreamApp;
import com.networknt.aws.lambda.handler.middleware.router.LambdaRouterMiddleware;
import com.networknt.aws.lambda.handler.middleware.metrics.APMMetricsMiddleware;
import com.networknt.exception.ExpiredTokenException;
import com.networknt.monad.Failure;
import com.networknt.security.VerificationException;
import com.networknt.status.Status;
import com.sun.net.httpserver.HttpServer;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.chain.Chain;
import com.networknt.aws.lambda.handler.middleware.token.TokenMiddleware;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.networknt.cache.CacheManager;
import com.networknt.client.oauth.Jwt;
import com.networknt.client.oauth.TokenInfo;
import com.networknt.config.Config;
import com.networknt.config.JsonMapper;
import com.networknt.monad.Result;
import com.networknt.monad.Success;
import com.networknt.oas.model.Operation;
import com.networknt.oas.model.Path;
import com.networknt.openapi.ApiNormalisedPath;
import com.networknt.openapi.OpenApiOperation;
import com.networknt.security.JwtVerifier;
import com.networknt.security.SecurityConfig;
import com.networknt.security.SwtVerifier;
import com.networknt.utility.Constants;
import org.jose4j.jwt.JwtClaims;
import org.jose4j.jwt.consumer.InvalidJwtException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.api.util.SetSystemProperty;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.networknt.aws.lambda.handler.middleware.audit.AuditMiddleware.AUDIT_ATTACHMENT_KEY;
import static org.junit.jupiter.api.Assertions.*;

@Isolated
class TokenPrivacyTest {
    private static final String PRIMARY = "primary-private-token";
    private static final String SCOPE = "scope-private-token";
    private static final String SECRET = "secret-first-secret-last";
    private static final String API_KEY = "api-key-private";
    private static final String CACHED = "cached-private-token-value";
    private static final String CLAIM = "private-claim-value";
    private static final String PATH = "/v1/pets";
    private static final String CONFIG = "token-privacy-security";
    private final Map<Logger, Level> levels = new HashMap<>();
    private final ListAppender<ILoggingEvent> events = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);

    @BeforeEach
    void captureLogs() {
        events.start();
        root.addAppender(events);
        for (String name : List.of("com.networknt", JwtVerifyMiddleware.class.getName(),
                SwtVerifyMiddleware.class.getName(), TokenMiddleware.class.getName(),
                LambdaApp.class.getName(), LambdaStreamApp.class.getName(), LambdaRouterMiddleware.class.getName())) {
            var logger = (Logger) LoggerFactory.getLogger(name);
            levels.put(logger, logger.getLevel());
            logger.setLevel(Level.TRACE);
        }
    }

    @AfterEach
    void restore() {
        levels.forEach(Logger::setLevel);
        root.detachAppender(events);
        events.stop();
        Config.getInstance().clearConfigCache(CONFIG);
    }

    private static SecurityConfig security(boolean scope) {
        var config = Config.getInstance();
        var settings = new HashMap<>(config.getJsonMapConfig("unified-bearer"));
        settings.put("enableVerifyScope", scope);
        config.putInConfigCache(CONFIG, settings);
        return SecurityConfig.load(CONFIG);
    }

    private static <T> T stub(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> null));
    }

    private static LightLambdaExchange exchange(String authorization) {
        return exchange(authorization, null);
    }

    private static LightLambdaExchange exchange(String authorization, Chain chain) {
        var headers = new HashMap<String, String>();
        if (authorization != null) headers.put(HeaderKey.AUTHORIZATION, authorization);
        headers.put(HeaderKey.SCOPE_TOKEN, "Bearer " + SCOPE);
        headers.put("X-Client-Id", "fixture-client");
        headers.put("X-Client-Secret", SECRET);
        headers.put("X-Api-Key", API_KEY);
        var exchange = new LightLambdaExchange(new LambdaContext("privacy"), chain);
        exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withPath(PATH).withHeaders(headers));
        var operation = new OpenApiOperation(new ApiNormalisedPath(PATH, ""), stub(Path.class), "get", stub(Operation.class));
        exchange.addAttachment(AUDIT_ATTACHMENT_KEY, new HashMap<>(Map.of(Constants.OPENAPI_OPERATION_STRING, operation)));
        return exchange;
    }

    private void assertPrivateLogs() {
        assertTrue(events.list.stream().anyMatch(event -> event.getLevel() == Level.TRACE
                || event.getLevel() == Level.DEBUG));
        for (var event : events.list) {
            String text = event.getFormattedMessage() + Arrays.deepToString(event.getArgumentArray());
            for (String value : List.of("primary-pr", "scope-priv", "secret-first", "secret-last", API_KEY, "cached-priv", CLAIM, "private-body", "private-cookie", "private-header")) {
                assertFalse(text.contains(value), () -> "Sensitive value in " + event.getLoggerName());
            }
            if (event.getLoggerName().equals(JwtVerifyMiddleware.class.getName())
                    || event.getLoggerName().equals(SwtVerifyMiddleware.class.getName())
                    || event.getLoggerName().equals(TokenMiddleware.class.getName())
                    || event.getLoggerName().equals(LambdaRouterMiddleware.class.getName())
                    || event.getLoggerName().equals(LambdaStreamApp.class.getName())) {
                assertNull(event.getThrowableProxy());
            }
        }
    }

    private void assertDiagnostic(String... fragments) {
        assertTrue(events.list.stream().filter(event -> event.getLevel() == Level.ERROR)
                .map(ILoggingEvent::getFormattedMessage)
                .anyMatch(message -> Arrays.stream(fragments).allMatch(message::contains)));
    }

    @Test
    @SetSystemProperty(key = "light_4j_config_password", value = "light")
    void applicationEntryPointsKeepRequestDataPrivate() throws Exception {
        var request = exchange("Bearer " + PRIMARY).getRequest();
        request.setPath("/health");
        request.setHttpMethod("GET");
        request.setBody("private-body");
        var context = new LambdaContext("privacy");
        var response = new LambdaApp().handleRequest(request, context);
        assertNotNull(response);
        var stream = new LambdaStreamApp();
        var input = new ByteArrayInputStream(JsonMapper.toJson(request).getBytes(StandardCharsets.UTF_8));
        stream.handleRequest(input, new ByteArrayOutputStream(), context);
        stream.handleRequest(new ByteArrayInputStream("private-body".getBytes(StandardCharsets.UTF_8)),
                new ByteArrayOutputStream(), context);
        assertTrue(events.list.stream().anyMatch(event -> event.getLoggerName().equals(LambdaStreamApp.class.getName())
                && event.getFormattedMessage().contains("Response status")));
        assertPrivateLogs();
    }

    @Test
    void routerKeepsResponseDataAndRejectedHeaderValuesPrivate() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", request -> {
            try (request) {
                byte[] body = "private-body".getBytes(StandardCharsets.UTF_8);
                request.getResponseHeaders().set("Content-Type", "text/plain");
                request.getResponseHeaders().set("Set-Cookie", "private-cookie");
                request.sendResponseHeaders(200, body.length);
                request.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var router = new LambdaRouterMiddleware() {
                @Override
                protected String resolveHost(String serviceId) {
                    return "http://127.0.0.1:" + server.getAddress().getPort();
                }
            };
            for (String method : List.of("GET", "POST")) {
                var exchange = exchange(null);
                var request = exchange.getRequest();
                request.setHttpMethod(method);
                request.setBody("fixture");
                request.getHeaders().put(HeaderKey.SERVICE_ID, "fixture-service");
                assertEquals(200, router.execute(exchange).getStatusCode());
                assertEquals("private-body", exchange.getResponse().getBody());

                var invalid = exchange(null);
                invalid.getRequest().setHttpMethod(method);
                invalid.getRequest().setBody("fixture");
                invalid.getRequest().getHeaders().put(HeaderKey.SERVICE_ID, "fixture-service");
                invalid.getRequest().getHeaders().put("X-Invalid", "private-header\ninvalid");
                assertEquals("ERR10089", router.execute(invalid).getCode());
            }
            assertPrivateLogs();
            assertDiagnostic("fixture-service", "IllegalArgumentException");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void expiredAndUnknownKeyFailuresHaveSafeDiagnostics() {
        var config = security(false);
        var verifier = new JwtVerifier(config) {
            @Override
            public JwtClaims verifyJwt(String token, boolean ignoreExpiry, boolean isToken, String prefix,
                                       String path, List<String> services) throws ExpiredTokenException {
                if (PRIMARY.equals(token)) throw new ExpiredTokenException(token);
                throw new VerificationException(token);
            }
        };
        var middleware = new JwtVerifyMiddleware(config, verifier);
        assertEquals("ERR10001", middleware.execute(exchange("Bearer " + PRIMARY)).getCode());
        assertEquals("ERR10000", middleware.execute(exchange("Bearer " + SCOPE)).getCode());
        assertPrivateLogs();
        assertDiagnostic("primary", "expired");
        assertDiagnostic("primary", "signing key");
        var scopeStatus = middleware.hasValidSecondaryScopes(SCOPE, new java.util.ArrayList<>(), false,
                null, PATH, null, new HashMap<>());
        assertEquals("ERR10003", scopeStatus.getCode());
        assertDiagnostic("scope", "signing key");
        assertPrivateLogs();
    }

    @Test
    void tokenAcquisitionFailureLogsOnlySafeDetails() {
        var middleware = new TokenMiddleware("token_test") {
            @Override
            public Result<Jwt> getJwtToken(String serviceId) {
                return Failure.of(new Status(401, null, "invalid_client", SECRET));
            }
        };
        var exchange = exchange(null);
        exchange.getRequest().getHeaders().put(HeaderKey.SERVICE_ID, "fixture-service");
        assertEquals(401, middleware.execute(exchange).getStatusCode());
        assertPrivateLogs();
        assertDiagnostic("fixture-service", "401");
    }

    @Test
    void metricsTraceOmitsPrimaryAndScopeClaims() {
        var chain = new Chain();
        chain.setFinalized(true);
        var exchange = exchange("Bearer " + PRIMARY, chain);
        exchange.addAttachment(LambdaApp.APP_ID, "privacy-test");
        var claims = new JwtClaims();
        claims.setSubject(CLAIM);
        var audit = new HashMap<String, Object>();
        audit.put(Constants.SUBJECT_CLAIMS, claims);
        audit.put(Constants.ACCESS_CLAIMS, claims);
        audit.put(Constants.CLIENT_ID_STRING, SECRET);
        audit.put(Constants.ENDPOINT_STRING, PATH);
        exchange.addAttachment(AUDIT_ATTACHMENT_KEY, audit);
        var metrics = new APMMetricsMiddleware() {
            @Override
            protected void startReporter(String appId) {
                // Exercise local metric collection without starting a background sender.
            }
        };
        metrics.injectMetrics(exchange, System.nanoTime(), "privacy-test", PATH);
        metrics.execute(exchange);
        exchange.getFinalizedRequest(false);
        exchange.setInitialResponse(new APIGatewayProxyResponseEvent().withStatusCode(200));
        exchange.executeChain();
        assertEquals(200, exchange.getFinalizedResponse(false).getStatusCode());
        assertTrue(events.list.stream().anyMatch(event -> event.getLoggerName().equals(APMMetricsMiddleware.class.getName())
                && event.getFormattedMessage().equals("Recorded response time metric")));
        assertPrivateLogs();
    }

    @Test
    void jwtClaimsAndScopeErrorsStayPrivate() {
        var config = security(true);
        var verifier = new JwtVerifier(config) {
            @Override
            public JwtClaims verifyJwt(String token, boolean ignoreExpiry, boolean isToken, String prefix,
                                       String path, List<String> services) throws InvalidJwtException {
                if (SCOPE.equals(token)) return parseJwt(token).getJwtClaims();
                var claims = new JwtClaims();
                claims.setSubject(CLAIM);
                return claims;
            }
        };
        var middleware = new JwtVerifyMiddleware(config, verifier);
        var status = middleware.execute(exchange("Bearer " + PRIMARY));
        assertEquals("ERR10003", status.getCode());
        assertPrivateLogs();
        assertDiagnostic("scope", "codes");
    }

    @Test
    void malformedJwtDoesNotExposeTheToken() {
        var config = security(false);
        var verifier = new JwtVerifier(config) {
            @Override
            public JwtClaims verifyJwt(String token, boolean ignoreExpiry, boolean isToken, String prefix,
                                       String path, List<String> services) throws InvalidJwtException {
                return parseJwt(token).getJwtClaims();
            }
        };
        var error = assertThrows(InvalidJwtException.class, () -> verifier.parseJwt(PRIMARY));
        assertTrue(error.getMessage().contains(PRIMARY));
        var status = new JwtVerifyMiddleware(config, verifier).execute(exchange("Bearer " + PRIMARY));
        assertEquals("ERR10000", status.getCode());
        assertPrivateLogs();
        assertDiagnostic("primary", String.valueOf(error.getErrorDetails().getFirst().getErrorCode()));
    }

    @Test
    void swtScopeFailureDoesNotExposeCredentials() {
        var config = security(true);
        var verifier = new SwtVerifier(config) {
            @Override
            public Result<TokenInfo> verifySwt(String token, String path, List<String> services,
                                               String clientId, String clientSecret) {
                assertEquals(SECRET, clientSecret);
                if (token.contains(SCOPE)) throw new IllegalStateException(token);
                return Success.of(new TokenInfo());
            }
        };
        var chain = new Chain();
        chain.addChainable(new SwtVerifyMiddleware(config, verifier));
        chain.setFinalized(true);
        var exchange = exchange("Bearer " + PRIMARY, chain);
        exchange.executeChain();
        var response = exchange.getFinalizedResponse(false);
        assertEquals(400, response.getStatusCode());
        assertTrue(response.getBody().contains("ERR10082"));
        assertFalse(response.getBody().contains(SCOPE));
        assertFalse(response.getBody().contains(SECRET));
        assertPrivateLogs();
        assertDiagnostic("Scope token verification failed", "IllegalStateException");
    }

    @Test
    void cachedTokenIsForwardedPrivatelyWithAndWithoutUserAuthorization() {
        var middleware = new TokenMiddleware("token_test");
        var cache = CacheManager.getInstance();
        String service = "token-privacy-fixture";
        var jwt = new Jwt();
        jwt.setJwt(CACHED);
        jwt.setExpire(System.currentTimeMillis() + 3600000);
        cache.put("token", service, JsonMapper.toJson(jwt));
        try {
            for (String auth : new String[]{null, "Bearer " + PRIMARY}) {
                var exchange = exchange(auth);
                var headers = exchange.getRequest().getHeaders();
                headers.remove(HeaderKey.SCOPE_TOKEN);
                headers.put(HeaderKey.SERVICE_ID, service);
                assertEquals(200, middleware.execute(exchange).getStatusCode());
                assertEquals("Bearer " + CACHED, headers.get(auth == null ? HeaderKey.AUTHORIZATION : HeaderKey.SCOPE_TOKEN));
            }
            assertPrivateLogs();
        } finally {
            cache.delete("token", service);
        }
    }
}
