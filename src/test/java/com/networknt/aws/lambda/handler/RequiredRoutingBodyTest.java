package com.networknt.aws.lambda.handler;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.middleware.router.LambdaRouterMiddleware;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.networknt.aws.lambda.handler.chain.Chain;
import com.networknt.aws.lambda.handler.middleware.specification.OpenApiMiddleware;
import com.networknt.aws.lambda.handler.middleware.validator.ValidatorMiddleware;
import com.networknt.openapi.OpenApiHelper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class RequiredRoutingBodyTest {
    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH"})
    void enforcesRequiredBodyBeforeRouting(String method) throws Exception {
        var previous = OpenApiMiddleware.helper;
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        server.createContext("/", http -> {
            calls.incrementAndGet();
            http.sendResponseHeaders(204, -1);
            http.close();
        });
        server.start();
        try {
            for (boolean required : new boolean[]{true, false}) {
                var chain = new Chain();
                chain.addChainable(new OpenApiMiddleware());
                OpenApiMiddleware.helper = new OpenApiHelper("""
                        {"openapi":"3.0.0","info":{"title":"body","version":"1"},
                         "paths":{"/v1/pets":{"%s":{"operationId":"pets",
                         "requestBody":{"required":%s,"content":{"application/json":{"schema":{"type":"object"}}}},
                         "responses":{"204":{"description":"ok"}}}}}}
                        """.formatted(method.toLowerCase(java.util.Locale.ROOT), required));
                chain.addChainable(new ValidatorMiddleware());
                chain.addChainable(new LambdaRouterMiddleware() {
                    @Override
                    protected String resolveHost(String serviceId) {
                        return "http://127.0.0.1:" + server.getAddress().getPort();
                    }
                });
                chain.setFinalized(true);
                var exchange = new LightLambdaExchange(new LambdaContext("body"), chain);
                exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withHttpMethod(method)
                        .withPath("/v1/pets").withHeaders(new HashMap<>(Map.of(HeaderKey.SERVICE_ID, "fixture"))));
                exchange.executeChain();
                var response = exchange.getFinalizedResponse(false);
                assertEquals(required ? 0 : 1, calls.get());
                assertEquals(required ? 400 : 204, response.getStatusCode());
                if (required) assertTrue(response.getBody().contains("ERR11014"));
            }
        } finally {
            OpenApiMiddleware.helper = previous;
            server.stop(0);
        }
    }
}
