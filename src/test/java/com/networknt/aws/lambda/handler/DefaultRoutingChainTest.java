package com.networknt.aws.lambda.handler;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.middleware.router.LambdaRouterMiddleware;
import com.networknt.aws.lambda.handler.middleware.security.UnifiedSecurityMiddleware;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.networknt.handler.config.HandlerConfig;
import com.networknt.utility.MapUtil;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class DefaultRoutingChainTest {
    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "proxy", "no-headers"})
    void defaultChainHandlesRoutedAndUnroutedRequests(String mode) throws Exception {
        var savedHandlers = new HashMap<>(Handler.handlers);
        var savedChains = new HashMap<>(Handler.handlerListById);
        var savedDefault = Handler.defaultChain;
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/Stage/v1/pets", http -> {
            byte[] body = ("\"routed-" + http.getRequestMethod() + "\"").getBytes(StandardCharsets.UTF_8);
            http.sendResponseHeaders(202, body.length);
            try (var out = http.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            boolean routed = "GET".equals(mode) || "POST".equals(mode);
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
                Handler.handlers.put("security", new UnifiedSecurityMiddleware("unified-security-review"));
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
            var request = new APIGatewayProxyRequestEvent().withPath("/v1/pets")
                    .withHttpMethod(routed ? mode : "GET");
            if (routed) {
                request.setHeaders(new HashMap<>(Map.of(HeaderKey.SERVICE_ID, "test")));
                if ("POST".equals(mode)) request.setBody("{}");
            }
            if ("proxy".equals(mode)) {
                request.setHeaders(new HashMap<>(Map.of("X-Traceability-Id", "test")));
            }
            exchange.setInitialRequest(request);
            exchange.executeChain();
            var result = exchange.getFinalizedResponse(false);
            if ("no-headers".equals(mode)) {
                // The test specification requires X-Traceability-Id.
                assertEquals(400, result.getStatusCode(), result.getBody());
                assertTrue(result.getBody().contains("ERR11017"));
                return;
            }
            assertEquals(routed ? 202 : 200, result.getStatusCode(), result.getBody());
            assertEquals(routed ? "\"routed-" + mode + "\"" : "{\"id\":1,\"name\":\"doggy\"}", result.getBody());
            assertEquals("value3", MapUtil.getValueIgnoreCase(result.getHeaders(), "key3").orElseThrow());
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
