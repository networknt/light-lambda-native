package com.networknt.aws.lambda.handler.middleware.security;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.Handler;
import com.networknt.aws.lambda.handler.LambdaHandler;
import com.networknt.aws.lambda.handler.chain.Chain;
import com.networknt.aws.lambda.handler.middleware.router.LambdaRouterMiddleware;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.networknt.client.oauth.TokenInfo;
import com.networknt.config.Config;
import com.networknt.config.ConfigException;
import com.networknt.monad.Result;
import com.networknt.monad.Success;
import com.networknt.oas.model.Operation;
import com.networknt.oas.model.Path;
import com.networknt.openapi.ApiNormalisedPath;
import com.networknt.openapi.OpenApiOperation;
import com.networknt.security.JwtVerifier;
import com.networknt.security.SecurityConfig;
import com.networknt.security.SwtVerifier;
import com.networknt.security.UnifiedSecurityConfig;
import com.networknt.status.Status;
import com.networknt.utility.Constants;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import org.jose4j.jwt.JwtClaims;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.networknt.aws.lambda.handler.middleware.audit.AuditMiddleware.AUDIT_ATTACHMENT_KEY;
import static org.junit.jupiter.api.Assertions.*;

@Isolated
class UnifiedSecurityGapsTest {
    private static final String POLICY = "unified-security-gaps";
    private static final String API_KEYS = "apikey-gaps";
    private static final String BASIC = "Basic " + Base64.getEncoder()
            .encodeToString("test:fixture".getBytes(StandardCharsets.UTF_8));
    private final Config config = Config.getInstance();
    private final Map<String, LambdaHandler> handlers = Handler.getHandlers();
    private final Map<String, LambdaHandler> saved = new HashMap<>(handlers);
    private APIGatewayProxyRequestEvent forwarded;
    private int verificationCalls;
    private String verifiedClientId;
    private OpenApiOperation operation;
    private final List<SwtCall> swtCalls = new ArrayList<>();

    private record SwtCall(String token, String clientId, String clientSecret) {}

    @BeforeEach
    void configure() {
        cache(POLICY, Map.of("enabled", true, "anonymousPrefixes", List.of("/health", "/public/"),
                "pathPrefixAuths", List.of(
                        Map.of("prefix", "/healthcare", "jwt", true),
                        Map.of("prefix", "/jwt", "jwt", true),
                        Map.of("prefix", "/swt", "swt", true),
                        Map.of("prefix", "/basic", "basic", true),
                        Map.of("prefix", "/apikey", "apikey", true))));
        cache(API_KEYS, Map.of("enabled", true, "hashEnabled", false, "pathPrefixAuths",
                List.of(Map.of("pathPrefix", "/apikey", "headerName", "X-Key", "apiKey", "fixture"))));
        Map<String, Object> security = new HashMap<>(config.getJsonMapConfig("unified-bearer"));
        security.put("passThroughClaims", Map.of("iss", "X-Issuer", "clientId", "X-Identity"));
        cache(SecurityConfig.CONFIG_NAME, security);
        registerTokenHandlers(SecurityConfig.load());
        handlers.put("basic", new BasicAuthMiddleware("unified-basic"));
        handlers.put("apikey", new ApiKeyMiddleware(API_KEYS));
    }

    private void registerTokenHandlers(SecurityConfig security) {
        handlers.put("jwt", new JwtVerifyMiddleware(security, new JwtVerifier(security) {
            @Override
            public JwtClaims verifyJwt(String token, boolean ignoreExpiry, boolean isToken, String prefix,
                                       String path, List<String> services) {
                verificationCalls++;
                var claims = new JwtClaims();
                claims.setIssuer("verified");
                if (verifiedClientId != null) claims.setClaim("clientId", verifiedClientId);
                return claims;
            }
        }));
        handlers.put("swt", new SwtVerifyMiddleware(security, new SwtVerifier(security) {
            @Override
            public Result<TokenInfo> verifySwt(String token, String path, List<String> services,
                                               String clientId, String clientSecret) {
                verificationCalls++;
                swtCalls.add(new SwtCall(token, clientId, clientSecret));
                var info = new TokenInfo();
                info.setIss("verified");
                info.setClientId(verifiedClientId);
                return Success.of(info);
            }
        }));
    }

    private void cache(String name, Map<String, Object> settings) {
        config.clearConfigCache(name);
        config.putInConfigCache(name, settings);
    }

    @AfterEach
    void restore() {
        handlers.clear();
        handlers.putAll(saved);
        for (String name : List.of(POLICY, API_KEYS, SecurityConfig.CONFIG_NAME)) config.clearConfigCache(name);
    }

    private static APIGatewayProxyRequestEvent request(String path) {
        var headers = new HashMap<String, String>();
        if (path.startsWith("/basic")) headers.put("Authorization", BASIC);
        if (path.startsWith("/jwt")) headers.put("Authorization", "Bearer eyJ.fixture.token");
        if (path.startsWith("/swt")) headers.put("Authorization", "Bearer opaque-fixture");
        if (path.startsWith("/apikey")) headers.put("X-Key", "fixture");
        return new APIGatewayProxyRequestEvent().withPath(path).withHttpMethod("GET").withHeaders(headers);
    }

    private APIGatewayProxyResponseEvent run(APIGatewayProxyRequestEvent request, LambdaHandler security,
                                             LambdaHandler backend) {
        var chain = new Chain();
        chain.addChainable(security);
        chain.addChainable(backend);
        chain.setFinalized(true);
        var exchange = new LightLambdaExchange(new LambdaContext("gaps"), chain);
        exchange.setInitialRequest(request);
        if (operation != null) {
            exchange.addAttachment(AUDIT_ATTACHMENT_KEY, new HashMap<>(Map.of(Constants.OPENAPI_OPERATION_STRING, operation)));
        }
        exchange.executeChain();
        return exchange.getFinalizedResponse(false);
    }

    private APIGatewayProxyResponseEvent run(APIGatewayProxyRequestEvent request) {
        return run(request, new UnifiedSecurityMiddleware(POLICY));
    }

    private APIGatewayProxyResponseEvent run(APIGatewayProxyRequestEvent request, LambdaHandler security) {
        return run(request, security, new LambdaHandler() {
            public boolean isEnabled() { return true; }

            public Status execute(LightLambdaExchange exchange) {
                forwarded = exchange.getFinalizedRequest(false);
                exchange.setInitialResponse(new APIGatewayProxyResponseEvent().withStatusCode(200));
                return successMiddlewareStatus();
            }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"/health/../jwt", "/health/%2e%2e/jwt", "/health/.%2E/jwt", "/health/%252e%252e/jwt",
            "/health/..%2fjwt", "/health/..%252Fjwt", "/health/..\\jwt", "/health/..%5cjwt", "/health/..;a=b/jwt",
            "/health/..%3ba=b/jwt", "/health/x/../../jwt", "/health/./../jwt", "/health/..", "/health/.",
            "/apikey/../basic"})
    void dotSegmentsNeverReachBackend(String path) {
        var response = run(request(path));
        assertNull(forwarded);
        assertEquals(400, response.getStatusCode());
        assertTrue(response.getBody().contains("ERR10099"), response.getBody());
    }

    private APIGatewayProxyResponseEvent route(APIGatewayProxyRequestEvent request, HttpServer server) {
        request.getHeaders().put("service_id", "fixture");
        return run(request, new UnifiedSecurityMiddleware(POLICY), new LambdaRouterMiddleware() {
            @Override
            protected String resolveHost(String serviceId) {
                return "http://127.0.0.1:" + server.getAddress().getPort();
            }
        });
    }

    @ParameterizedTest
    @CsvSource({"/health,", "/basic,", "/apikey,", "/jwt,verified-id", "/swt,verified-id", "/jwt,", "/swt,"})
    void routerForwardsOnlyVerifiedClientId(String path, String expectedId) throws Exception {
        mapClientIdToSwtHeader(expectedId);
        var received = new AtomicReference<Headers>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext("/", exchange -> {
            received.set(exchange.getRequestHeaders());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            assertEquals(200, route(withSwtCredentials(path), server).getStatusCode());
            var headers = received.get();
            assertNotNull(headers);
            assertNull(headers.get("X-Client-Secret"));
            assertEquals(expectedId == null ? null : List.of(expectedId), headers.get("X-Client-Id"));
            assertEquals(List.of("a", "b"), headers.get("Other"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void routerNeverForwardsDotSegments() throws Exception {
        var calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            for (String path : List.of("/health", "/health/../jwt")) {
                var response = route(request(path), server);
                assertEquals(path.equals("/health") ? 200 : 400, response.getStatusCode(), path);
                assertEquals(1, calls.get(), path);
            }
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/health", "/health/", "/health/live", "/health/.well-known", "/health/...",
            "/health/v1.2/a..b", "/health/a%20b", "/health/%2Ehidden", "/public/", "/public/page"})
    void anonymousPathsReachBackend(String path) {
        assertEquals(200, run(request(path)).getStatusCode());
        assertNotNull(forwarded);
    }

    @Test
    void anonymousPrefixesMatchWholeSegments() {
        assertTrue(run(request("/healthcare")).getBody().contains("ERR10002"));
        assertTrue(run(request("/health-check")).getBody().contains("ERR10078"));
        assertTrue(run(request("/public")).getBody().contains("ERR10078"));
        assertNull(forwarded);
        for (String prefix : List.of("/", "")) {
            cache(POLICY, Map.of("enabled", true, "anonymousPrefixes", List.of(prefix)));
            assertEquals(prefix.isEmpty() ? 400 : 200, run(request("/healthcare")).getStatusCode(), prefix);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "empty", "unrelated"})
    void unifiedApiKeyPolicyRequiresMatchingEntry(String entries) {
        Map<String, Object> settings = new HashMap<>(Map.of("enabled", true));
        if (entries.equals("empty")) settings.put("pathPrefixAuths", List.of());
        if (entries.equals("unrelated")) settings.put("pathPrefixAuths",
                List.of(Map.of("pathPrefix", "/other", "headerName", "X-Key", "apiKey", "fixture")));
        cache(API_KEYS, settings);
        var handler = new ApiKeyMiddleware(API_KEYS);
        handlers.put("apikey", handler);
        var response = run(request("/apikey"));
        assertNull(forwarded);
        assertEquals(401, response.getStatusCode());
        assertTrue(response.getBody().contains("ERR10075"));

        // The standalone handler still skips paths without an entry.
        var exchange = new LightLambdaExchange(new LambdaContext("gaps"), null);
        exchange.setInitialRequest(request("/apikey"));
        assertEquals(200, handler.execute(exchange).getStatusCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/health", "/basic", "/apikey", "/jwt", "/swt"})
    void onlyVerifiedClaimsReachBackend(String path) {
        var request = request(path);
        request.getHeaders().putAll(Map.of("X-Issuer", "forged", "x-issuer", "forged", "x-identity", "forged",
                "Other", "keep"));
        request.setMultiValueHeaders(Map.of("X-ISSUER", List.of("forged"), "X-Identity", List.of("forged"),
                "Other", List.of("a", "b")));
        assertEquals(200, run(request).getStatusCode());
        boolean token = List.of("/jwt", "/swt").contains(path);
        assertEquals(token ? "verified" : null, forwarded.getHeaders().get("X-Issuer"));
        assertNull(forwarded.getHeaders().get("x-issuer"));
        assertNull(forwarded.getHeaders().get("x-identity"));
        assertEquals("keep", forwarded.getHeaders().get("Other"));
        assertEquals(Map.of("Other", List.of("a", "b")), forwarded.getMultiValueHeaders());
    }

    private static APIGatewayProxyRequestEvent withSwtCredentials(String path) {
        var request = request(path);
        request.getHeaders().putAll(Map.of("x-CLIENT-id", "client", "X-CLIENT-SECRET", "secret", "Other", "keep"));
        request.setMultiValueHeaders(Map.of("X-Client-ID", List.of("client"), "x-client-secret", List.of("secret"),
                "Other", List.of("a", "b")));
        return request;
    }

    private void assertSwtCredentialsRemoved() {
        assertNotNull(forwarded);
        assertTrue(forwarded.getHeaders().keySet().stream().noneMatch(name ->
                name.equalsIgnoreCase("X-Client-Id") || name.equalsIgnoreCase("X-Client-Secret")));
        assertEquals("keep", forwarded.getHeaders().get("Other"));
        assertEquals(Map.of("Other", List.of("a", "b")), forwarded.getMultiValueHeaders());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/health", "/basic", "/apikey", "/jwt", "/swt"})
    void unifiedSecurityRemovesSwtCredentialsOnEveryPolicy(String path) {
        assertEquals(200, run(withSwtCredentials(path)).getStatusCode());
        if (path.equals("/swt")) {
            assertEquals(List.of(new SwtCall("opaque-fixture", "client", "secret")), swtCalls);
        } else {
            assertTrue(swtCalls.isEmpty());
        }
        assertSwtCredentialsRemoved();
    }

    @ParameterizedTest
    @ValueSource(strings = {"primary", "scope", "missing-spec"})
    void standaloneSwtRemovesCredentialsAfterVerification(String scenario) {
        var settings = new HashMap<>(SecurityConfig.load().getMappedConfig());
        settings.put("enableVerifyScope", true);
        settings.put("skipVerifyScopeWithoutSpec", true);
        cache(SecurityConfig.CONFIG_NAME, settings);
        registerTokenHandlers(SecurityConfig.load());

        var request = withSwtCredentials("/swt");
        operation = scenario.equals("missing-spec") ? operationWithoutSpec("/swt")
                : new OpenApiOperation(new ApiNormalisedPath("/swt", ""), stub(Path.class), "get", stub(Operation.class));
        var expected = new ArrayList<SwtCall>();
        expected.add(new SwtCall("opaque-fixture", "client", "secret"));
        if (scenario.equals("scope")) {
            request.getHeaders().put(HeaderKey.SCOPE_TOKEN, "Bearer scope-fixture");
            expected.add(new SwtCall("Bearer scope-fixture", "client", "secret"));
        }

        assertEquals(200, run(request, handlers.get("swt")).getStatusCode());
        assertEquals(expected, swtCalls);
        assertEquals("verified", forwarded.getHeaders().get("X-Issuer"));
        assertSwtCredentialsRemoved();
    }

    @ParameterizedTest
    @CsvSource(nullValues = "omitted", textBlock = """
            # unified, scope, configured ID, configured secret, request ID, request secret
              false,   false, omitted,       omitted,           SWT-Client, SWT-Secret
              true,    false, omitted,       omitted,           SWT-Client, SWT-Secret
              false,   true,  omitted,       omitted,           SWT-Client, SWT-Secret
              true,    true,  omitted,       omitted,           SWT-Client, SWT-Secret
              false,   true,  X-Id,          omitted,           X-Id,       SWT-Secret
              true,    false, X-Id,          omitted,           X-Id,       SWT-Secret
              false,   false, omitted,       X-Secret,          SWT-Client, X-Secret
              true,    true,  omitted,       X-Secret,          SWT-Client, X-Secret
              false,   true,  '  ',          '',                SWT-Client, SWT-Secret
              true,    true,  '',            '  ',              SWT-Client, SWT-Secret
              false,   false, X-Id,          '  ',              X-Id,       SWT-Secret
              true,    false, '  ',          X-Secret,          SWT-Client, X-Secret
            """)
    void partialSwtConfigVerifiesBeforeReplacingCredentials(boolean unified, boolean scopeToken,
            String configuredId, String configuredSecret, String idHeader, String secretHeader) {
        var settings = new HashMap<>(config.getJsonMapConfig("swt-partial"));
        if (configuredId != null) settings.put("swtClientIdHeader", configuredId);
        if (configuredSecret != null) settings.put("swtClientSecretHeader", configuredSecret);
        if (scopeToken) {
            settings.put("enableVerifyScope", true);
            settings.put("passThroughClaims", Map.of("clientId", "swt-client"));
            verifiedClientId = "verified-id";
        }
        cache(SecurityConfig.CONFIG_NAME, settings);
        registerTokenHandlers(SecurityConfig.load());

        var request = request("/swt");
        request.getHeaders().putAll(Map.of(idHeader, "client", secretHeader, "secret"));
        request.setMultiValueHeaders(Map.of(idHeader, List.of("client"), secretHeader, List.of("secret")));
        if (scopeToken) {
            operation = new OpenApiOperation(new ApiNormalisedPath("/swt", ""), stub(Path.class), "get", stub(Operation.class));
            request.getHeaders().put(HeaderKey.SCOPE_TOKEN, "Bearer scope-fixture");
        }

        var security = unified ? new UnifiedSecurityMiddleware(POLICY) : handlers.get("swt");
        assertEquals(200, run(request, security).getStatusCode());
        assertSwtCalls(scopeToken);
        assertEquals(verifiedClientId, forwarded.getHeaders().get("swt-client"));
        assertFalse(forwarded.getHeaders().containsKey(idHeader));
        assertFalse(forwarded.getHeaders().containsKey(secretHeader));
        assertTrue(forwarded.getMultiValueHeaders().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"false,verified-id", "false,", "true,verified-id", "true,"})
    void partialSwtConfigReplacesSecretOnlyWithVerifiedClaim(boolean unified, String claim) {
        var settings = new HashMap<>(config.getJsonMapConfig("swt-partial"));
        settings.put("swtClientIdHeader", "X-Client-Id");
        settings.put("enableVerifyScope", true);
        settings.put("passThroughClaims", Map.of("clientId", "swt-secret"));
        verifiedClientId = claim;
        cache(SecurityConfig.CONFIG_NAME, settings);
        registerTokenHandlers(SecurityConfig.load());

        var request = request("/swt");
        request.getHeaders().putAll(Map.of("x-CLIENT-id", "client", "Swt-SECRET", "secret",
                HeaderKey.SCOPE_TOKEN, "Bearer scope-fixture"));
        request.setMultiValueHeaders(Map.of("X-Client-ID", List.of("client"), "SWT-secret", List.of("secret")));
        operation = new OpenApiOperation(new ApiNormalisedPath("/swt", ""), stub(Path.class), "get", stub(Operation.class));

        var security = unified ? new UnifiedSecurityMiddleware(POLICY) : handlers.get("swt");
        assertEquals(200, run(request, security).getStatusCode());
        assertSwtCalls(true);
        var expected = new HashMap<>(Map.of("Authorization", "Bearer opaque-fixture",
                HeaderKey.SCOPE_TOKEN, "Bearer scope-fixture"));
        if (claim != null) expected.put("swt-secret", claim);
        assertEquals(expected, forwarded.getHeaders());
        assertTrue(forwarded.getMultiValueHeaders().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"swt-client", "swt-secret"})
    void partialSwtConfigChecksDefaultHeadersBeforeVerification(String name) {
        cache(SecurityConfig.CONFIG_NAME, new HashMap<>(config.getJsonMapConfig("swt-partial")));
        registerTokenHandlers(SecurityConfig.load());
        var request = request("/swt");
        request.getHeaders().put(name, "client");
        request.setMultiValueHeaders(Map.of(name, List.of("different")));
        assertEquals(400, run(request).getStatusCode());
        assertTrue(swtCalls.isEmpty());
        assertNull(forwarded);
    }

    @ParameterizedTest
    @CsvSource({"false,true", "false,false", "true,false"})
    void skippedPathsRemoveDefaultSwtCredentials(boolean unified, boolean explicitNames) {
        var settings = new HashMap<>(config.getJsonMapConfig("swt-partial"));
        if (explicitNames) {
            settings.put("swtClientIdHeader", "swt-client");
            settings.put("swtClientSecretHeader", "swt-secret");
        }
        cache(SecurityConfig.CONFIG_NAME, settings);
        registerTokenHandlers(SecurityConfig.load());
        var request = request("/health")
                .withHeaders(Map.of("SWT-client", "client", "swt-SECRET", "secret", "SWT-Secret", "another", "Other", "keep"))
                .withMultiValueHeaders(Map.of("Swt-Secret", List.of("secret", "another"), "SWT-CLIENT", List.of("client")));
        var security = unified ? new UnifiedSecurityMiddleware(POLICY) : handlers.get("swt");
        assertEquals(200, run(request, security).getStatusCode());
        assertTrue(swtCalls.isEmpty());
        assertEquals(Map.of("Other", "keep"), forwarded.getHeaders());
        assertTrue(forwarded.getMultiValueHeaders().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/jwt", "/swt"})
    void unifiedSecurityPreservesVerifiedClaimWithSwtHeaderName(String path) {
        mapClientIdToSwtHeader("verified-id");
        assertEquals(200, run(request(path)).getStatusCode());
        assertEquals("verified-id", forwarded.getHeaders().get("X-Client-Id"));
    }

    @ParameterizedTest
    @CsvSource({"/jwt,true,false", "/swt,true,false", "/swt,false,false", "/swt,true,true", "/swt,false,true"})
    void verifiedClaimReplacesIncomingSwtCredentials(String path, boolean unified, boolean scopeToken) {
        mapClientIdToSwtHeader("verified-id", scopeToken);
        var security = unified ? new UnifiedSecurityMiddleware(POLICY) : handlers.get("swt");
        var request = withSwtCredentials(path);
        if (scopeToken) {
            operation = new OpenApiOperation(new ApiNormalisedPath(path, ""), stub(Path.class), "get", stub(Operation.class));
            request.getHeaders().put(HeaderKey.SCOPE_TOKEN, "Bearer scope-fixture");
        }
        assertEquals(200, run(request, security).getStatusCode());
        if (path.equals("/swt")) assertSwtCalls(scopeToken);
        assertEquals("verified-id", forwarded.getHeaders().get("X-Client-Id"));
        assertNull(forwarded.getHeaders().get("x-CLIENT-id"));
        assertNull(forwarded.getHeaders().get("X-CLIENT-SECRET"));
        assertEquals(Map.of("Other", List.of("a", "b")), forwarded.getMultiValueHeaders());
    }

    private void assertSwtCalls(boolean scopeToken) {
        var primary = new SwtCall("opaque-fixture", "client", "secret");
        var secondary = new SwtCall("Bearer scope-fixture", "client", "secret");
        assertEquals(scopeToken ? List.of(primary, secondary) : List.of(primary), swtCalls);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/jwt", "/swt"})
    void missingClaimDoesNotExposeIncomingSwtCredentials(String path) {
        mapClientIdToSwtHeader(null);
        assertEquals(200, run(withSwtCredentials(path)).getStatusCode());
        assertSwtCredentialsRemoved();
    }

    private void mapClientIdToSwtHeader(String clientId) {
        mapClientIdToSwtHeader(clientId, false);
    }

    private void mapClientIdToSwtHeader(String clientId, boolean verifyScope) {
        verifiedClientId = clientId;
        var settings = new HashMap<>(SecurityConfig.load().getMappedConfig());
        settings.put("enableVerifyScope", verifyScope);
        settings.put("passThroughClaims", Map.of("clientId", "X-Client-Id"));
        cache(SecurityConfig.CONFIG_NAME, settings);
        registerTokenHandlers(SecurityConfig.load());
    }

    @ParameterizedTest
    @ValueSource(strings = {"jwt", "swt"})
    void standaloneTokenHandlersRejectDotSegmentsBeforeVerification(String alias) {
        for (String suffix : List.of("/./admin", "/..", "/%2e%2E/admin", "/..;a=b/admin")) {
            String path = "/" + alias + suffix;
            var response = run(request(path), handlers.get(alias));
            assertEquals(400, response.getStatusCode(), path);
            assertTrue(response.getBody().contains("ERR10099"), response.getBody());
            assertEquals(0, verificationCalls, path);
            assertNull(forwarded, path);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"jwt", "swt"})
    void standaloneTokenHandlersVerifyDottedNames(String alias) {
        var response = run(request("/" + alias + "/.well-known/file.txt"), handlers.get(alias));
        assertEquals(200, response.getStatusCode());
        assertEquals(1, verificationCalls);
        assertEquals("verified", forwarded.getHeaders().get("X-Issuer"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"jwt", "swt"})
    void standaloneTokenHandlersProtectEarlyExits(String alias) {
        Map<String, Object> settings = new HashMap<>(SecurityConfig.load().getMappedConfig());
        settings.put("skipPathPrefixes", List.of("/health"));
        settings.put("enableVerifyScope", true);
        settings.put("skipVerifyScopeWithoutSpec", true);
        cache(SecurityConfig.CONFIG_NAME, settings);
        registerTokenHandlers(SecurityConfig.load());

        for (String path : List.of("/health", "/health/.well-known/file.txt")) {
            var skipped = standalone(path, null);
            assertEquals(200, handlers.get(alias).execute(skipped).getStatusCode(), path);
            assertNull(skipped.getRequest().getHeaders().get("x-issuer"));
        }

        var rejected = standalone("/health/../admin", null);
        var status = handlers.get(alias).execute(rejected);
        assertEquals(400, status.getStatusCode());
        assertEquals("ERR10099", status.getCode());
        assertNull(rejected.getRequest().getHeaders().get("x-issuer"));
        assertEquals(0, verificationCalls);

        var withoutSpec = standalone("/" + alias, request("/" + alias).getHeaders().get("Authorization"));
        withoutSpec.addAttachment(AUDIT_ATTACHMENT_KEY, new HashMap<>(Map.of(
                Constants.OPENAPI_OPERATION_STRING, operationWithoutSpec("/" + alias))));
        assertEquals(200, handlers.get(alias).execute(withoutSpec).getStatusCode());
        assertNull(withoutSpec.getRequest().getHeaders().get("x-issuer"));
        assertEquals("verified", withoutSpec.getRequest().getHeaders().get("X-Issuer"));
    }

    private static OpenApiOperation operationWithoutSpec(String path) {
        return new OpenApiOperation(new ApiNormalisedPath(path, ""), stub(Path.class), "get", stub(Operation.class)) {
            @Override
            public Operation getOperation() { return null; }
        };
    }

    private static <T> T stub(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> null));
    }

    private static LightLambdaExchange standalone(String path, String authorization) {
        var exchange = new LightLambdaExchange(new LambdaContext("gaps"), null);
        var headers = new HashMap<>(Map.of("x-issuer", "forged"));
        if (authorization != null) headers.put("Authorization", authorization);
        exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withPath(path).withHeaders(headers));
        return exchange;
    }

    @Test
    void hmacProfileFailsAtStartup() {
        var rules = List.of(Map.of("prefix", "/webhook", "jwt", true, "hmacProfile", "github"));
        cache(POLICY, Map.of("enabled", true, "pathPrefixAuths", rules));
        assertNotNull(UnifiedSecurityConfig.load(POLICY));
        var failure = assertThrows(ConfigException.class, () -> new UnifiedSecurityMiddleware(POLICY));
        assertTrue(failure.getMessage().contains("/webhook"));
        cache(POLICY, Map.of("enabled", false, "pathPrefixAuths", rules));
        assertFalse(new UnifiedSecurityMiddleware(POLICY).isEnabled());
    }
}
