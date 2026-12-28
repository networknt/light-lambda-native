package com.networknt.aws.lambda.handler;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.chain.Chain;
import com.networknt.aws.lambda.handler.middleware.router.LambdaRouterMiddleware;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import com.networknt.aws.lambda.handler.middleware.security.ApiKeyMiddleware;
import com.networknt.aws.lambda.handler.middleware.security.BasicAuthMiddleware;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class CredentialRoutingTest {
    @ParameterizedTest
    @ValueSource(strings = {"repeat", "different", "case", "same", "basic"})
    void ambiguousCredentialsStopBeforeRouting(String mode) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var seen = new AtomicReference<List<String>>();
        server.createContext("/", http -> {
            try (http) {
                seen.set(http.getRequestHeaders().get("X-Key"));
                http.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        try {
            var chain = new Chain();
            boolean basic = mode.equals("basic");
            chain.addChainable(basic ? new BasicAuthMiddleware("basic-auth-memory") : new ApiKeyMiddleware("routing-apikey"));
            chain.addChainable(new LambdaRouterMiddleware() {
                @Override
                protected String resolveHost(String id) {
                    return "http://127.0.0.1:" + server.getAddress().getPort();
                }
            });
            chain.setFinalized(true);
            var exchange = new LightLambdaExchange(new LambdaContext("credential"), chain);
            var single = new HashMap<>(Map.of(HeaderKey.SERVICE_ID, "fixture", "X-Key", "fixture"));
            var multi = switch (mode) {
                case "different" -> Map.of("x-key", List.of("other"));
                case "case" -> Map.of("X-KEY", List.of("fixture"), "x-key", List.of("other"));
                case "same" -> Map.of("x-key", List.of("fixture"));
                case "basic" -> Map.of("authorization", List.of("other", "Basic abc"));
                default -> Map.of("X-Key", List.of("other", "fixture"));
            };
            if (basic) single.put("Authorization", "Basic abc");
            exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withHttpMethod("GET").withPath("/v1/pets")
                    .withHeaders(single).withMultiValueHeaders(multi));
            exchange.executeChain();
            var response = exchange.getFinalizedResponse(false);
            if (mode.equals("same")) {
                assertEquals(204, response.getStatusCode());
                assertEquals(List.of("fixture"), seen.get());
            } else {
                assertNull(seen.get());
                assertEquals(400, response.getStatusCode());
                assertTrue(response.getBody().contains("AMBIGUOUS_SECURITY_HEADER"));
            }
        } finally {
            server.stop(0);
        }
    }
}
