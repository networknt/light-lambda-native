package com.networknt.aws.lambda.handler;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.chain.Chain;
import com.networknt.aws.lambda.handler.middleware.specification.OpenApiMiddleware;
import com.networknt.aws.lambda.handler.middleware.validator.ValidatorMiddleware;
import com.networknt.aws.lambda.handler.middleware.router.LambdaRouterMiddleware;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.networknt.openapi.OpenApiHelper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class RoutedQueryTest {
    static Stream<Arguments> queryCases() {
        var single = Map.of("tag", "b");
        return Stream.of(
                Arguments.of(single, Map.of("tag", List.of("invalid", "b")), 400, null),
                Arguments.of(single, Map.of("tag", List.of("a", "invalid")), 400, null),
                Arguments.of(single, Map.of("tag", List.of("a", "invalid", "b")), 400, null),
                Arguments.of(null, Map.of("tag", List.of("invalid", "b")), 400, null),
                Arguments.of(single, Map.of("tag", List.of()), 400, null),
                Arguments.of(single, Collections.singletonMap("tag", null), 400, null),
                Arguments.of(single, Map.of("Tag", List.of()), 200, "tag=b"),
                Arguments.of(Map.of("tag", "b", "filter", "invalid"), Map.of("filter", List.of()), 200, "tag=b"),
                Arguments.of(single, Map.of("tag", List.of("a", "b")), 200, "tag=a&tag=b"),
                Arguments.of(null, Map.of("tag", List.of("a", "b")), 200, "tag=a&tag=b"));
    }

    @ParameterizedTest
    @MethodSource("queryCases")
    void validatesRepeatedValuesBeforeRouting(Map<String, String> single, Map<String, List<String>> multi,
                                              int expectedStatus, String expectedQuery) throws Exception {
        var previous = OpenApiMiddleware.helper;
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var query = new AtomicReference<String>();
        var calls = new AtomicInteger();
        server.createContext("/Stage/v1/pets", http -> {
            calls.incrementAndGet();
            query.set(http.getRequestURI().getRawQuery());
            http.sendResponseHeaders(200, -1);
            http.close();
        });
        server.start();
        try {
            var chain = new Chain();
            chain.addChainable(new OpenApiMiddleware());
            OpenApiMiddleware.helper = new OpenApiHelper("""
                    {"openapi":"3.0.0","info":{"title":"query","version":"1"},
                     "paths":{"/v1/pets":{"get":{"operationId":"pets","parameters":[
                       {"name":"tag","in":"query","required":true,"schema":{"type":"string","pattern":"^[ab]$"}},
                       {"name":"filter","in":"query","schema":{"type":"string","pattern":"^ok$"}}
                     ],"responses":{"200":{"description":"ok"}}}}}}
                    """);
            chain.addChainable(new ValidatorMiddleware());
            chain.addChainable(new LambdaRouterMiddleware() {
                @Override
                protected String resolveHost(String serviceId) {
                    return "http://127.0.0.1:" + server.getAddress().getPort();
                }
            });
            chain.setFinalized(true);
            var exchange = new LightLambdaExchange(new LambdaContext("query"), chain);
            var event = new APIGatewayProxyRequestEvent().withHttpMethod("GET").withPath("/v1/pets")
                    .withHeaders(new HashMap<>(Map.of(HeaderKey.SERVICE_ID, "fixture")))
                    .withMultiValueQueryStringParameters(multi);
            event.setQueryStringParameters(single);
            exchange.setInitialRequest(event);
            exchange.executeChain();
            var response = exchange.getFinalizedResponse(false);
            assertEquals(expectedStatus, response.getStatusCode(), response.getBody());
            assertEquals(expectedStatus == 200 ? 1 : 0, calls.get());
            assertEquals(expectedQuery, query.get());
            assertEquals(single, event.getQueryStringParameters());
            assertEquals(multi, event.getMultiValueQueryStringParameters());
        } finally {
            OpenApiMiddleware.helper = previous;
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "DELETE", "POST", "PUT", "PATCH"})
    void forwardsQueryAfterRewrite(String method) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var query = new AtomicReference<String>();
        server.createContext("/Stage/v1/pets", http -> {
            query.set(http.getRequestURI().getRawQuery());
            http.sendResponseHeaders(200, -1);
            http.close();
        });
        server.start();
        try {
            var router = new LambdaRouterMiddleware() {
                @Override
                protected String resolveHost(String serviceId) {
                    return "http://127.0.0.1:" + server.getAddress().getPort();
                }
            };
            var event = new APIGatewayProxyRequestEvent().withHttpMethod(method).withPath("/v1/pets")
                    .withBody("{}").withHeaders(new HashMap<>(Map.of(HeaderKey.SERVICE_ID, "fixture")))
                    .withPathParameters(Map.of("id", "route"))
                    .withQueryStringParameters(Map.of("id", "route", "a b", "x+y&z=é"));
            if (!"DELETE".equals(method)) {
                event.setMultiValueQueryStringParameters(Map.of("a b", List.of("one", "two+&", "two+&"),
                        "blank", List.of(""), "id", List.of("query")));
            }
            var exchange = new LightLambdaExchange(new LambdaContext("query"), null);
            exchange.setInitialRequest(event);
            assertEquals(200, router.execute(exchange).getStatusCode());
            assertNotNull(query.get());
            if ("DELETE".equals(method)) {
                assertEquals("a%20b=x%2By%26z%3D%C3%A9", query.get());
            } else {
                assertEquals(5, query.get().split("&").length);
                assertTrue(query.get().contains("a%20b=one&a%20b=two%2B%26&a%20b=two%2B%26"));
                assertTrue(query.get().contains("blank="));
                assertTrue(query.get().contains("id=query"));
            }
        } finally {
            server.stop(0);
        }
    }
}
