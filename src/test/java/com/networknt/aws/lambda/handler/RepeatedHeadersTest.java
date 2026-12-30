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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import com.networknt.aws.lambda.handler.middleware.header.HeaderMaps;
import com.networknt.aws.lambda.handler.middleware.header.ResponseHeaderMiddleware;
import com.sun.net.httpserver.Headers;
import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class RepeatedHeadersTest {
    @Test
    void routesHeadersAndKeepsCookiesThroughResponseUpdates() throws Exception {
        var received = new AtomicReference<Headers>();
        var cookies = List.of("a=one; Expires=Wed, 21 Oct 2037 07:28:00 GMT", "b=two; HttpOnly");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", http -> {
            try (http) {
                received.set(http.getRequestHeaders());
                var headers = http.getResponseHeaders();
                cookies.forEach(cookie -> headers.add("Set-Cookie", cookie));
                headers.add("Connection", "X-Hop");
                headers.add("X-Hop", "ignore");
                headers.add("header3", "remove");
                http.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        try {
            var request = new APIGatewayProxyRequestEvent().withHttpMethod("GET").withPath("/v1/pets")
                    .withHeaders(new HashMap<>(Map.of(HeaderKey.SERVICE_ID, "fixture", "X-Filter", "b", "X-One", "1")))
                    .withMultiValueHeaders(Map.of("x-filter", List.of("a", "b", "b"), "X-Only", List.of("1", "2"),
                            "SERVICE_ID", List.of("fixture"), "Host", List.of("invalid"),
                            "authorization", List.of("old"), "x-scope-token", List.of("old")));
            HeaderMaps.set(request, "Authorization", "new");
            HeaderMaps.set(request, "X-Scope-Token", "scope");
            var exchange = new LightLambdaExchange(new LambdaContext("headers"), null);
            exchange.setInitialRequest(request);
            assertEquals(200, router(server).execute(exchange).getStatusCode());
            var headers = received.get();
            assertEquals(List.of("a", "b", "b"), headers.get("X-Filter"));
            assertEquals(List.of("1", "2"), headers.get("X-Only"));
            assertEquals(List.of("1"), headers.get("X-One"));
            assertEquals(List.of("new"), headers.get("Authorization"));
            assertEquals(List.of("scope"), headers.get("X-Scope-Token"));
            assertNull(headers.get(HeaderKey.SERVICE_ID));
            assertEquals(200, new ResponseHeaderMiddleware("header_test").execute(exchange).getStatusCode());
            var response = exchange.getResponse();
            assertEquals(cookies.get(0), response.getHeaders().get("set-cookie"));
            var multi = response.getMultiValueHeaders();
            assertEquals(cookies, multi.get("set-cookie"));
            assertEquals(List.of("value3"), multi.get("key3"));
            for (String name : List.of("header3", "connection", "x-hop", "content-length")) {
                assertFalse(multi.containsKey(name));
                assertFalse(response.getHeaders().containsKey(name));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void respectsHeaderSelectionEvenWithoutSingleHeaders() {
        var exchange = new LightLambdaExchange(new LambdaContext("selection"), null);
        var event = new APIGatewayProxyRequestEvent().withHttpMethod("GET").withPath("/v1/pets")
                .withMultiValueHeaders(Map.of("x-Name", List.of("a'b", "c'd"), "X-Other", List.of("a'b")));
        exchange.setInitialRequest(event);
        assertEquals(200, new SanitizerMiddleware("selected_headers").execute(exchange).getStatusCode());
        assertEquals(List.of("a\\'b", "c\\'d"), event.getMultiValueHeaders().get("x-Name"));
        assertEquals(List.of("a'b"), event.getMultiValueHeaders().get("X-Other"));
    }

    private LambdaRouterMiddleware router(HttpServer server) {
        return new LambdaRouterMiddleware() {
            @Override
            protected String resolveHost(String id) {
                return "http://127.0.0.1:" + server.getAddress().getPort();
            }
        };
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"schema\":{}", "\"schema\":{\"$ref\":\"#/components/schemas/Any\"}",
            "\"content\":{\"text/plain\":{\"schema\":{\"type\":\"string\"}}}"})
    void acceptsInheritedQueryWithoutUsableSchema(String declaration) {
        var previous = OpenApiMiddleware.helper;
        try {
            var chain = new Chain();
            chain.addChainable(new OpenApiMiddleware());
            OpenApiMiddleware.helper = new OpenApiHelper("""
                    {"openapi":"3.0.0","info":{"title":"queries","version":"1"},
                     "components":{"schemas":{"Any":{}}},
                     "paths":{"/v1/pets":{"parameters":[
                     {"name":"filter","in":"query","required":true,%s}],
                     "get":{"operationId":"pets","responses":{"204":{"description":"ok"}}}}}}
                    """.formatted(declaration));
            chain.addChainable(new ValidatorMiddleware());
            chain.setFinalized(true);
            for (String mode : List.of("single", "repeated", "missing")) {
                var event = new APIGatewayProxyRequestEvent().withHttpMethod("GET").withPath("/v1/pets")
                        .withHeaders(new HashMap<>());
                if (mode.equals("single")) event.setQueryStringParameters(Map.of("filter", "one"));
                if (mode.equals("repeated")) event.setMultiValueQueryStringParameters(Map.of("filter", List.of("one", "two")));
                var exchange = new LightLambdaExchange(new LambdaContext("query"), chain);
                exchange.setInitialRequest(event);
                exchange.executeChain();
                if (mode.equals("missing")) {
                    assertTrue(exchange.getFinalizedResponse(false).getBody().contains("ERR11000"));
                } else {
                    assertFalse(exchange.hasFailedState(), mode);
                }
            }
        } finally {
            OpenApiMiddleware.helper = previous;
        }
    }

    @ParameterizedTest
    @CsvSource({"query,true", "query,false", "header,true", "header,false"})
    void checksCompleteCollectionsBeforeDispatch(String location, boolean routed) throws Exception {
        var previous = OpenApiMiddleware.helper;
        var calls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", http -> {
            try (http) {
                calls.incrementAndGet();
                http.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        try {
            var chain = new Chain();
            chain.addChainable(new OpenApiMiddleware());
            OpenApiMiddleware.helper = new OpenApiHelper("""
                    {"openapi":"3.1.0","info":{"title":"collections","version":"1"},
                     "components":{"schemas":{"Ids":{"type":"array","minItems":3,"maxItems":3,
                         "items":{"type":"integer"}}}},
                     "paths":{"/v1/pets":{"parameters":[
                     {"name":"Tag","in":"%s","required":true,"schema":{"$ref":"#/components/schemas/Ids"}}],
                     "get":{"operationId":"pets","responses":{"204":{"description":"ok"}}}}}}
                    """.formatted(location));
            chain.addChainable(new ValidatorMiddleware());
            if (routed) chain.addChainable(router(server));
            else chain.addChainable(new MiddlewareHandler() {
                @Override
                public boolean isEnabled() { return true; }

                @Override
                public com.networknt.status.Status execute(LightLambdaExchange exchange) {
                    calls.incrementAndGet();
                    return successMiddlewareStatus();
                }
            });
            chain.setFinalized(true);
            var valid = List.of("1", "2", "3");
            for (var values : List.of(valid, List.of("bad", "2", "3"), List.of("1", "bad", "3"),
                    List.of("1", "2", "bad"), List.of("1", "2"), List.of("1", "2", "3", "4"))) {
                calls.set(0);
                var headers = new HashMap<String, String>();
                if (routed) headers.put(HeaderKey.SERVICE_ID, "fixture");
                var event = new APIGatewayProxyRequestEvent().withHttpMethod("GET").withPath("/v1/pets")
                        .withHeaders(headers);
                if ("header".equals(location)) {
                    headers.put("Tag", String.join(", ", values));
                    event.setMultiValueHeaders(Map.of("tAG", values));
                } else {
                    event.setQueryStringParameters(Map.of("Tag", values.getLast()));
                    event.setMultiValueQueryStringParameters(Map.of("Tag", values));
                }
                var exchange = new LightLambdaExchange(new LambdaContext("collections"), chain);
                exchange.setInitialRequest(event);
                exchange.executeChain();
                if (valid.equals(values)) {
                    assertFalse(exchange.hasFailedState());
                    assertEquals(1, calls.get());
                } else {
                    assertEquals(0, calls.get(), values.toString());
                    assertEquals(400, exchange.getFinalizedResponse(false).getStatusCode(), values.toString());
                }
            }
        } finally {
            OpenApiMiddleware.helper = previous;
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void validatesAndEncodesBeforeDispatch(boolean routed) throws Exception {
        var previous = OpenApiMiddleware.helper;
        var received = new AtomicReference<Headers>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", http -> {
            try (http) {
                received.set(http.getRequestHeaders());
                http.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        try {
            var chain = new Chain();
            chain.addChainable(new OpenApiMiddleware());
            OpenApiMiddleware.helper = new OpenApiHelper("""
                    {"openapi":"3.0.0","info":{"title":"headers","version":"1"},
                     "paths":{"/v1/pets":{"parameters":[
                     {"name":"filter","in":"query","schema":{"type":"string","pattern":"^ok$"}},
                     {"name":"mode","in":"query","schema":{"type":"string","pattern":"^old$"}},
                     {"name":"X-Path","in":"header","required":true,"schema":{"type":"string","pattern":"^ok$"}},
                     {"name":"X-Mode","in":"header","schema":{"type":"string","pattern":"^old$"}}],
                     "get":{"operationId":"pets","parameters":[
                     {"name":"mode","in":"query","schema":{"type":"string","pattern":"^ok$"}},
                     {"name":"x-mode","in":"header","schema":{"type":"string","pattern":"^ok$"}}],
                     "responses":{"204":{"description":"ok"}}}}}}
                    """);
            chain.addChainable(new SanitizerMiddleware("sanitizer_test"));
            chain.addChainable(new ValidatorMiddleware());
            var proxy = new AtomicReference<APIGatewayProxyRequestEvent>();
            if (routed) chain.addChainable(router(server));
            else chain.addChainable(new MiddlewareHandler() {
                @Override
                public boolean isEnabled() { return true; }

                @Override
                public com.networknt.status.Status execute(LightLambdaExchange exchange) {
                    proxy.set(exchange.getFinalizedRequest(false));
                    return successMiddlewareStatus();
                }
            });
            chain.setFinalized(true);
            for (String invalid : List.of("X-PATH", "X-Mode", "middle", "last", "single",
                    "queryFirst", "queryMiddle", "queryLast", "none")) {
                var single = new HashMap<>(Map.of("X-Path", "ok", "X-Mode", "ok", "X-Name", "O'Brien"));
                if (routed) single.put(HeaderKey.SERVICE_ID, "fixture");
                var multi = new HashMap<String, List<String>>();
                multi.put("X-PATH", List.of("ok", "ok"));
                multi.put("X-Mode", List.of("ok", "ok"));
                multi.put("x-name", List.of("a'b", "O'Brien"));
                if (invalid.equals("last")) multi.put("X-Mode", List.of("ok", "bad"));
                else if (invalid.equals("middle")) multi.put("X-Mode", List.of("ok", "bad", "ok"));
                else if (invalid.equals("single")) single.put("X-Mode", "bad");
                else if (invalid.startsWith("X-")) multi.put(invalid, List.of("bad", "ok"));
                else single.remove("X-Path");
                var event = new APIGatewayProxyRequestEvent().withHttpMethod("GET").withPath("/v1/pets")
                        .withHeaders(single).withMultiValueHeaders(multi)
                        .withMultiValueQueryStringParameters(Map.of("mode", List.of("ok", "ok"), "filter",
                                List.of(invalid.equals("queryFirst") ? "bad" : "ok",
                                        invalid.equals("queryMiddle") ? "bad" : "ok",
                                        invalid.equals("queryLast") ? "bad" : "ok")));
                var exchange = new LightLambdaExchange(new LambdaContext("dispatch"), chain);
                exchange.setInitialRequest(event);
                exchange.executeChain();
                if (!invalid.equals("none")) {
                    assertNull(received.get());
                    assertNull(proxy.get());
                    assertEquals(400, exchange.getFinalizedResponse(false).getStatusCode());
                } else {
                    var expected = List.of("a\\'b", "O\\'Brien");
                    assertEquals("O\\'Brien", event.getHeaders().get("X-Name"));
                    assertEquals(expected, event.getMultiValueHeaders().get("x-name"));
                    if (routed) assertEquals(expected, received.get().get("X-Name"));
                    else assertEquals(expected, proxy.get().getMultiValueHeaders().get("x-name"));
                }
            }
        } finally {
            OpenApiMiddleware.helper = previous;
            server.stop(0);
        }
    }
}
