package com.networknt.aws.lambda.handler;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.chain.Chain;
import com.networknt.aws.lambda.handler.middleware.router.LambdaRouterMiddleware;
import com.networknt.aws.lambda.handler.middleware.sanitizer.SanitizerMiddleware;
import com.networknt.aws.lambda.handler.middleware.specification.OpenApiMiddleware;
import com.networknt.aws.lambda.handler.middleware.validator.ValidatorMiddleware;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.networknt.openapi.OpenApiHelper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class DeleteRoutingTest {
    private static final String JSON = "{\"name\":\"O'Brien\"}";
    private static final String SANITIZED = "{\"name\":\"O\\\\'Brien\"}";

    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH", "DELETE"})
    void sanitizesBase64WithoutValidatorAndRejectsCompressedJson(String method) {
        for (boolean compressed : new boolean[]{false, true}) {
            var exchange = new LightLambdaExchange(new LambdaContext("proxy"), null);
            var headers = new HashMap<>(Map.of("Content-Type", "application/json"));
            if (compressed) headers.put("content-encoding", "gzip");
            var request = new APIGatewayProxyRequestEvent().withHttpMethod(method).withPath("/v1/pets")
                    .withHeaders(headers).withIsBase64Encoded(true)
                    .withBody(Base64.getEncoder().encodeToString(JSON.getBytes(StandardCharsets.UTF_8)));
            exchange.setInitialRequest(request);
            var status = new SanitizerMiddleware("sanitizer_test").execute(exchange);
            assertEquals(compressed ? 415 : 200, status.getStatusCode());
            assertTrue(request.getIsBase64Encoded());
            if (!compressed) assertEquals(SANITIZED,
                    new String(Base64.getDecoder().decode(request.getBody()), StandardCharsets.UTF_8));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"plain", "encoded", "binary", "optional", "required", "invalid"})
    void sendsCheckedBytes(String mode) throws Exception {
        var previous = OpenApiMiddleware.helper;
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var bytes = new AtomicReference<byte[]>();
        var method = new AtomicReference<String>();
        server.createContext("/", http -> {
            try (http) {
                method.set(http.getRequestMethod());
                bytes.set(http.getRequestBody().readAllBytes());
                http.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        try {
            var chain = new Chain();
            chain.addChainable(new OpenApiMiddleware());
            OpenApiMiddleware.helper = new OpenApiHelper("""
                    {"openapi":"3.0.0","info":{"title":"delete","version":"1"},
                     "paths":{"/v1/pets":{"delete":{"operationId":"remove",
                     "requestBody":{"required":%s,"content":{"application/json":{"schema":{"type":"object"}},
                     "application/octet-stream":{"schema":{"type":"string","format":"binary"}}}},
                     "responses":{"204":{"description":"ok"}}}}}}
                    """.formatted(!mode.equals("optional")));
            chain.addChainable(new SanitizerMiddleware("sanitizer_test"));
            chain.addChainable(new ValidatorMiddleware());
            chain.addChainable(new LambdaRouterMiddleware() {
                @Override
                protected String resolveHost(String id) {
                    return "http://127.0.0.1:" + server.getAddress().getPort();
                }
            });
            chain.setFinalized(true);
            var exchange = new LightLambdaExchange(new LambdaContext("delete"), chain);
            boolean binary = mode.equals("binary");
            byte[] original = binary ? new byte[]{0, -1, 42} : JSON.getBytes(StandardCharsets.UTF_8);
            String body = switch (mode) {
                case "encoded", "binary" -> Base64.getEncoder().encodeToString(original);
                case "invalid" -> "%%%";
                case "plain" -> JSON;
                default -> null;
            };
            exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withHttpMethod("DELETE").withPath("/v1/pets")
                    .withHeaders(new HashMap<>(Map.of(HeaderKey.SERVICE_ID, "fixture", "Content-Type",
                            binary ? "application/octet-stream" : "application/json")))
                    .withBody(body).withIsBase64Encoded(binary || mode.equals("encoded") || mode.equals("invalid")));
            exchange.executeChain();
            var response = exchange.getFinalizedResponse(false);
            if (mode.equals("required") || mode.equals("invalid")) {
                assertNull(method.get());
                assertEquals(400, response.getStatusCode());
            } else {
                assertEquals(204, response.getStatusCode(), response.getBody());
                assertEquals("DELETE", method.get());
                assertArrayEquals(binary ? original : body == null ? new byte[0] :
                        SANITIZED.getBytes(StandardCharsets.UTF_8), bytes.get());
            }
        } finally {
            OpenApiMiddleware.helper = previous;
            server.stop(0);
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"DELETE,true","DELETE,false","POST,true","PUT,true","PATCH,true"})
    void sanitizesProxyPayloadWithoutChangingTransport(String method, boolean encoded) {
        var previous = OpenApiMiddleware.helper;
        try {
            var chain = new Chain();
            chain.addChainable(new OpenApiMiddleware());
            OpenApiMiddleware.helper = new OpenApiHelper("""
                    {"openapi":"3.0.0","info":{"title":"delete","version":"1"},
                     "paths":{"/v1/pets":{"%s":{"operationId":"remove",
                     "requestBody":{"required":true,"content":{"application/json":{"schema":{"type":"object"}}}},
                     "responses":{"204":{"description":"ok"}}}}}}
                    """.formatted(method.toLowerCase(java.util.Locale.ROOT)));
            var proxy = new AtomicReference<APIGatewayProxyRequestEvent>();
            chain.addChainable(new SanitizerMiddleware("sanitizer_test"));
            chain.addChainable(new ValidatorMiddleware());
            chain.addChainable(new MiddlewareHandler() {
                @Override
                public boolean isEnabled() { return true; }

                @Override
                public com.networknt.status.Status execute(LightLambdaExchange exchange) {
                    proxy.set(exchange.getFinalizedRequest(false));
                    return successMiddlewareStatus();
                }
            });
            chain.setFinalized(true);
            var exchange = new LightLambdaExchange(new LambdaContext("proxy"), chain);
            exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withHttpMethod(method).withPath("/v1/pets")
                    .withHeaders(new HashMap<>(Map.of("Content-Type", "application/json"))).withIsBase64Encoded(encoded)
                    .withBody(encoded ? Base64.getEncoder().encodeToString(JSON.getBytes(StandardCharsets.UTF_8)) : JSON));
            exchange.executeChain();
            var request = proxy.get();
            assertNotNull(request);
            assertEquals(encoded, request.getIsBase64Encoded());
            assertEquals(encoded ? Base64.getEncoder().encodeToString(SANITIZED.getBytes(StandardCharsets.UTF_8))
                    : SANITIZED, request.getBody());
        } finally {
            OpenApiMiddleware.helper = previous;
        }
    }
}
