package com.networknt.aws.lambda.handler;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.middleware.router.LambdaRouterMiddleware;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.Base64;
import java.nio.charset.StandardCharsets;
import com.networknt.aws.lambda.handler.chain.Chain;
import com.networknt.aws.lambda.handler.middleware.sanitizer.SanitizerMiddleware;
import com.networknt.aws.lambda.handler.middleware.specification.OpenApiMiddleware;
import com.networknt.aws.lambda.handler.middleware.validator.ValidatorMiddleware;
import com.networknt.config.JsonMapper;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class EncodedRoutingTest {
    @ParameterizedTest
    @ValueSource(strings = {"json", "sanitized", "binary", "malformed", "invalid-json"})
    void routesDecodedBytesOnlyAfterChecks(String mode) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var received = new AtomicReference<byte[]>();
        server.createContext("/", http -> {
            received.set(http.getRequestBody().readAllBytes());
            http.sendResponseHeaders(202, -1);
            http.close();
        });
        server.start();
        try {
            var chain = new Chain();
            chain.addChainable(new OpenApiMiddleware());
            if ("sanitized".equals(mode)) chain.addChainable(new SanitizerMiddleware());
            chain.addChainable(new ValidatorMiddleware());
            chain.addChainable(new LambdaRouterMiddleware() {
                @Override
                protected String resolveHost(String serviceId) {
                    return "http://127.0.0.1:" + server.getAddress().getPort();
                }
            });
            chain.setFinalized(true);
            var exchange = new LightLambdaExchange(new LambdaContext("encoded"), chain);
            boolean binary = "binary".equals(mode);
            byte[] bytes = binary ? new byte[]{0, -1, 1, 42}
                    : ("invalid-json".equals(mode) ? "{bad" : "{\"name\":\"O'Brien\"}").getBytes(StandardCharsets.UTF_8);
            var request = new APIGatewayProxyRequestEvent().withHttpMethod("POST").withPath("/v1/pets")
                    .withHeaders(new HashMap<>(Map.of(HeaderKey.SERVICE_ID, "fixture", "X-Traceability-Id", "test",
                            "Content-Type", binary ? "application/octet-stream" : "application/json")))
                    .withIsBase64Encoded(true)
                    .withBody("malformed".equals(mode) ? "*bad*" : Base64.getEncoder().encodeToString(bytes));
            exchange.setInitialRequest(request);
            exchange.executeChain();
            var response = exchange.getFinalizedResponse(false);
            if ("malformed".equals(mode) || "invalid-json".equals(mode)) {
                assertEquals(400, response.getStatusCode(), response.getBody());
                assertNull(received.get());
                return;
            }
            assertEquals(202, response.getStatusCode(), response.getBody());
            if ("sanitized".equals(mode)) {
                assertEquals("O\\'Brien", JsonMapper.string2Map(new String(received.get(), StandardCharsets.UTF_8)).get("name"));
            } else {
                assertArrayEquals(bytes, received.get());
            }
        } finally {
            server.stop(0);
        }
    }
}
