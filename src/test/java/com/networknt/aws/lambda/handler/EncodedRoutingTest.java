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
import com.networknt.config.JsonMapper;
import com.networknt.openapi.OpenApiHelper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class EncodedRoutingTest {
    @ParameterizedTest
    @CsvSource({
            "json, 202",
            "sanitized, 202",
            "binary, 202",
            "unsupported-binary, 415",
            "malformed, 400",
            "invalid-json, 400"
    })
    void routesDecodedBytesOnlyAfterChecks(String mode, int expectedStatus) throws Exception {
        var previous = OpenApiMiddleware.helper;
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
            if ("binary".equals(mode)) {
                OpenApiMiddleware.helper = new OpenApiHelper("""
                        {"openapi":"3.0.0","info":{"title":"upload","version":"1"},
                         "paths":{"/v1/pets":{"post":{"operationId":"upload",
                         "requestBody":{"required":true,"content":{
                           "application/octet-stream":{"schema":{"type":"string","format":"binary"}}}},
                         "responses":{"202":{"description":"Accepted"}}}}}}
                        """);
            }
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
            boolean binary = "binary".equals(mode) || "unsupported-binary".equals(mode);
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
            assertEquals(expectedStatus, response.getStatusCode(), response.getBody());
            if (expectedStatus != 202) {
                assertNull(received.get());
                return;
            }
            if ("sanitized".equals(mode)) {
                assertEquals("O\\'Brien", JsonMapper.string2Map(new String(received.get(), StandardCharsets.UTF_8)).get("name"));
            } else {
                assertArrayEquals(bytes, received.get());
            }
        } finally {
            OpenApiMiddleware.helper = previous;
            server.stop(0);
        }
    }
}
