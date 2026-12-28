package com.networknt.aws.lambda.handler;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.middleware.router.LambdaRouterMiddleware;
import com.networknt.aws.lambda.handler.middleware.security.ApiKeyMiddleware;
import com.networknt.aws.lambda.handler.middleware.security.UnifiedSecurityMiddleware;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.networknt.config.JsonMapper;
import com.networknt.handler.config.HandlerConfig;
import com.networknt.utility.MapUtil;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class DefaultRoutingChainTest {
    @Test
    void outboundCredentialsAndRoutingFollowCallerChecks() {
        var order = List.of("specification", "security", "sanitizer", "validator", "token", "router");
        var request = HandlerConfig.load().getChains().get("request");
        assertEquals(order, request.stream().filter(order::contains).toList());
    }

    @ParameterizedTest
    @CsvSource({
            "GET, 202,",
            "POST, 202,",
            "missing-key, 401, ERR10075",
            "invalid-key, 401, ERR10075",
            "missing-header, 400, ERR11017",
            "unknown-path, 404, ERR10007",
            "proxy, 200,",
            "no-headers, 400, ERR11017"
    })
    void defaultChainHandlesRoutedAndUnroutedRequests(String mode, int expectedStatus, String error) throws Exception {
        var savedHandlers = new HashMap<>(Handler.handlers);
        var savedChains = new HashMap<>(Handler.handlerListById);
        var savedDefault = Handler.defaultChain;
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        var forwardedBody = new AtomicReference<String>();
        var forwardedHeader = new AtomicReference<String>();
        server.createContext("/", http -> {
            calls.incrementAndGet();
            forwardedBody.set(new String(http.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            forwardedHeader.set(http.getRequestHeaders().getFirst("X-Label"));
            if (!"/Stage/v1/pets".equals(http.getRequestURI().getPath())) {
                http.sendResponseHeaders(404, -1);
                http.close();
                return;
            }
            byte[] body = ("\"routed-" + http.getRequestMethod() + "\"").getBytes(StandardCharsets.UTF_8);
            http.getResponseHeaders().set("Content-Type", "application/json");
            http.sendResponseHeaders(202, body.length);
            try (var out = http.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            boolean routed = !"proxy".equals(mode) && !"no-headers".equals(mode);
            var config = HandlerConfig.load();
            // Only initialize handlers used by the default chain. Unused standalone auth
            // providers require a separate configuration password.
            for (String definition : config.getHandlers()) {
                var handler = Handler.splitClassAndName(definition);
                if (config.getDefaultHandlers().contains(handler.first)
                        || config.getChains().values().stream().anyMatch(chain -> chain.contains(handler.first))) {
                    Handler.handlers.put(handler.first, (LambdaHandler) handler.second.getDeclaredConstructor().newInstance());
                }
            }
            Handler.handlers.put("router", new LambdaRouterMiddleware() {
                @Override
                protected String resolveHost(String serviceId) {
                    return "http://127.0.0.1:" + server.getAddress().getPort();
                }
            });
            if (routed) {
                Handler.handlers.put("security", new UnifiedSecurityMiddleware("routing-security"));
                Handler.handlers.put("apikey", new ApiKeyMiddleware("routing-apikey"));
            }
            Handler.initChains(config);
            Handler.initDefaultHandlers(config);
            var chain = Handler.getDefaultChain();
            assertTrue(chain.getChain().contains(Handler.handlers.get("proxy")));
            assertTrue(chain.getChain().contains(Handler.handlers.get("specification")));
            if (routed) {
                assertTrue(chain.getChain().contains(Handler.handlers.get("security")));
            }
            var exchange = new LightLambdaExchange(new LambdaContext("routing"), chain);
            var request = new APIGatewayProxyRequestEvent()
                    .withPath("unknown-path".equals(mode) ? "/v1/unknown" : "/v1/pets")
                    .withHttpMethod("POST".equals(mode) ? "POST" : "GET");
            if (routed) {
                var headers = new HashMap<String, String>();
                headers.put(HeaderKey.SERVICE_ID, "test");
                if (!"missing-key".equals(mode)) {
                    headers.put("X-Key", "invalid-key".equals(mode) ? "wrong" : "fixture");
                }
                if (!"missing-header".equals(mode)) headers.put("X-Traceability-Id", "test");
                if ("POST".equals(mode)) {
                    headers.put("Content-Type", "application/json");
                    headers.put("X-Label", "O'Brien");
                    request.setBody("{\"id\":1,\"name\":\"O'Brien\"}");
                }
                request.setHeaders(headers);
            }
            if ("proxy".equals(mode)) {
                request.setHeaders(new HashMap<>(Map.of("X-Traceability-Id", "test")));
            }
            exchange.setInitialRequest(request);
            exchange.executeChain();
            var result = exchange.getFinalizedResponse(false);
            assertEquals(routed && error == null ? 1 : 0, calls.get(), "downstream HTTP calls");
            assertEquals(expectedStatus, result.getStatusCode(), result.getBody());
            if (error != null) {
                assertTrue(exchange.hasFailedState());
                assertTrue(result.getBody().contains(error), result.getBody());
                return;
            }
            assertEquals(routed ? "\"routed-" + mode + "\"" : "{\"id\":1,\"name\":\"doggy\"}", result.getBody());
            assertEquals("value3", MapUtil.getValueIgnoreCase(result.getHeaders(), "key3").orElseThrow());
            if ("POST".equals(mode)) {
                assertEquals("O\\'Brien", JsonMapper.string2Map(forwardedBody.get()).get("name"));
                assertEquals("O\\'Brien", forwardedHeader.get());
            }
            assertFalse(exchange.hasFailedState());
        } finally {
            server.stop(0);
            Handler.handlers.clear();
            Handler.handlers.putAll(savedHandlers);
            Handler.handlerListById.clear();
            Handler.handlerListById.putAll(savedChains);
            Handler.defaultChain = savedDefault;
        }
    }
}
