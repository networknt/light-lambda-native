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
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class RoutedQueryTest {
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
