package com.networknt.aws.lambda.handler;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.middleware.header.RequestHeaderMiddleware;
import com.networknt.aws.lambda.handler.middleware.router.LambdaRouterMiddleware;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class RouterRequestTest {
    @Test
    void proxyHandoffRetainsGatewayHeadersInBothMaps() {
        var headers = Map.of("Connection", "X-Tenant", "X-Tenant", "verified");
        var multi = Map.of("connection", List.of("X-Scopes"), "X-Scopes", List.of("read", "write"));
        var exchange = new LightLambdaExchange(new LambdaContext("proxy"), null);
        exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withHttpMethod("GET").withPath("/v1/pets")
                .withHeaders(headers).withMultiValueHeaders(multi));
        var event = exchange.getFinalizedRequest(false);
        assertEquals(headers, event.getHeaders());
        assertEquals(multi, event.getMultiValueHeaders());
    }

    @Test
    void middlewareHeadersSurviveCallerConnectionOptions() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var received = new AtomicReference<Headers>();
        server.createContext("/", http -> {
            try (http) {
                received.set(http.getRequestHeaders());
                http.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        try {
            var router = new LambdaRouterMiddleware() {
                @Override
                protected String resolveHost(String id) {
                    return "http://127.0.0.1:" + server.getAddress().getPort();
                }
            };
            var request = new APIGatewayProxyRequestEvent().withHttpMethod("GET").withPath("/v1/pets")
                    .withHeaders(Map.of(HeaderKey.SERVICE_ID, "fixture", "CONNECTION", "Key1, X-Tenant, SERVICE_ID",
                            "Key1", "caller", "X-Tenant", "verified"))
                    .withMultiValueHeaders(Map.of("connection", List.of("X-Other", " kEyA "),
                            "X-Other", List.of("caller")));
            var exchange = new LightLambdaExchange(new LambdaContext("headers"), null);
            exchange.setInitialRequest(request);
            assertEquals(200, new RequestHeaderMiddleware("header_test").execute(exchange).getStatusCode());
            assertEquals("fixture", request.getHeaders().get(HeaderKey.SERVICE_ID));
            assertEquals(200, router.execute(exchange).getStatusCode());
            assertEquals("value1", received.get().getFirst("key1"));
            assertEquals("valueA", received.get().getFirst("keyA"));
            assertEquals("verified", received.get().getFirst("X-Tenant"));
            assertEquals(List.of("caller"), request.getMultiValueHeaders().get("X-Other"));
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "DELETE", "POST", "PUT", "PATCH"})
    void forwardsOrdinaryHeadersAndAllowsAbsentBody(String method) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var received = new AtomicReference<Headers>();
        var requestLine = new AtomicReference<String>();
        server.createContext("/", http -> {
            try (http) {
                received.set(http.getRequestHeaders());
                requestLine.set(http.getRequestMethod() + ":" + http.getRequestBody().readAllBytes().length);
                http.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        try {
            var router = new LambdaRouterMiddleware() {
                @Override
                protected String resolveHost(String id) {
                    return "http://127.0.0.1:" + server.getAddress().getPort();
                }
            };
            for (boolean restricted : new boolean[]{false, true}) {
                var headers = new HashMap<>(Map.of(HeaderKey.SERVICE_ID, "fixture", "X-Test", "keep"));
                if (restricted) headers.putAll(Map.of("hOsT", "original.invalid", "Connection", "close, X-Hop",
                        "CONTENT-length", "321", "Expect", "100-continue", "Upgrade", "custom"));
                if (restricted) headers.putAll(Map.of("Keep-Alive", "timeout=5", "Proxy-Connection", "close",
                        "TE", "trailers", "Trailer", "Digest", "x-hop", "keep", "X-Other", "keep"));
                var exchange = new LightLambdaExchange(new LambdaContext("empty"), null);
                exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withHttpMethod(method)
                        .withPath("/v1/pets").withHeaders(headers).withIsBase64Encoded(restricted)
                        .withMultiValueHeaders(Map.of("connection", List.of("X-Other"))));
                received.set(null);
                assertEquals(200, router.execute(exchange).getStatusCode());
                assertEquals(method + ":0", requestLine.get());
                var forwarded = received.get();
                assertEquals("127.0.0.1:" + server.getAddress().getPort(), forwarded.getFirst("Host"));
                assertEquals("keep", forwarded.getFirst("X-Test"));
                for (String name : List.of("Keep-Alive", "Proxy-Connection", "TE", "Trailer")) {
                    assertFalse(forwarded.containsKey(name), name);
                }
                if (restricted) {
                    assertEquals("keep", forwarded.getFirst("X-Hop"));
                    assertEquals("keep", forwarded.getFirst("X-Other"));
                }
            }
        } finally {
            server.stop(0);
        }
    }
}
