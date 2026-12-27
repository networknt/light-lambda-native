package com.networknt.aws.lambda.middleware.transformer;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.LambdaHandler;
import com.networknt.aws.lambda.handler.middleware.audit.AuditMiddleware;
import com.networknt.aws.lambda.handler.middleware.cors.ResponseCorsMiddleware;
import com.networknt.aws.lambda.handler.middleware.header.ResponseHeaderMiddleware;
import com.networknt.aws.lambda.handler.chain.Chain;
import com.networknt.aws.lambda.handler.middleware.transformer.RequestTransformerMiddleware;
import com.networknt.aws.lambda.handler.middleware.transformer.ResponseTransformerMiddleware;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.networknt.status.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TransformerChainTest {
    private boolean reachedNext;
    private boolean audited;

    private LightLambdaExchange run(boolean response, String body) {
        return run(response, body, "POST");
    }

    private LightLambdaExchange run(boolean response, String body, String method) {
        var chain = new Chain();
        chain.addChainable(response ? new ResponseTransformerMiddleware("reqtrans_test")
                : new RequestTransformerMiddleware("reqtrans_test"));
        if ("reply".equals(body)) {
            chain.addChainable(new AuditMiddleware() {
                @Override
                public boolean isEnabled() { return true; }

                @Override
                public Status execute(LightLambdaExchange exchange) {
                    audited = exchange.isRequestInProgress();
                    return super.execute(exchange);
                }
            });
        }
        chain.addChainable(new LambdaHandler() {
            public boolean isEnabled() { return true; }

            public Status execute(LightLambdaExchange exchange) {
                reachedNext = true;
                if (!response) {
                    var request = exchange.getFinalizedRequest(false);
                    exchange.setInitialResponse(new APIGatewayProxyResponseEvent().withStatusCode(200)
                            .withBody(request.getBody()).withHeaders(request.getHeaders()));
                }
                return successMiddlewareStatus();
            }
        });
        if ("reply".equals(body)) {
            chain.addChainable(new ResponseHeaderMiddleware());
            chain.addChainable(new ResponseCorsMiddleware());
        }
        chain.setFinalized(true);
        var exchange = new LightLambdaExchange(new LambdaContext("sequence"), chain);
        var event = new APIGatewayProxyRequestEvent().withHttpMethod(method)
                .withPath("/v1/pets/sequence").withBody(body);
        if ("existing".equals(body)) {
            event.setHeaders(Map.of("Old", "obsolete", "fIrSt", "stale", "Source", "request"));
        }
        if ("reply".equals(body)) {
            event.setHeaders(Map.of("Origin", "https://example.com"));
        }
        exchange.setInitialRequest(event);
        if ("remove".equals(body)) {
            // Exercise a missing map at the transformer boundary, after exchange initialization.
            event.setHeaders(null);
        }
        if (response) {
            exchange.getFinalizedRequest(false);
            var backend = new APIGatewayProxyResponseEvent().withStatusCode(200).withBody(body);
            if ("existing".equals(body)) {
                backend.setHeaders(Map.of("Old", "obsolete", "fIrSt", "stale", "Source", "response"));
            }
            exchange.setInitialResponse(backend);
        }
        exchange.executeChain();
        return exchange;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void successiveRulesSeeUpdatedBodyAndInitiallyAbsentHeaders(boolean response) {
        var exchange = run(response, "original");
        assertTrue(reachedNext);
        var result = exchange.getFinalizedResponse(false);
        assertEquals("changed-one", result.getBody());
        assertEquals(Map.of("First", "one"), result.getHeaders());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void removesHeadersIgnoringCaseAndUsesTheCorrectHeaderSource(boolean response) {
        var result = run(response, "existing").getFinalizedResponse(false);
        String source = response ? "response" : "request";
        assertEquals(Map.of("Source", source, "First", source), result.getHeaders());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void removalAloneLeavesAbsentHeadersUnset(boolean response) {
        var result = run(response, "remove").getFinalizedResponse(false);
        assertEquals(200, result.getStatusCode());
        assertNull(result.getHeaders());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void firstValidationErrorStopsProcessing(boolean response) {
        var exchange = run(response, "reject");
        assertFalse(reachedNext);
        assertTrue(exchange.hasFailedState());
        var result = exchange.getFinalizedResponse(false);
        assertEquals(401, result.getStatusCode());
        assertTrue(result.getBody().contains("ERR10001"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void uppercaseRuleMethodMatchesMixedCaseRequest(boolean response) {
        var result = run(response, "original", "PaTcH").getFinalizedResponse(false);
        assertTrue(reachedNext);
        assertEquals("changed-one", result.getBody());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void differentMethodDoesNotRunRules(boolean response) {
        var result = run(response, "original", "GET").getFinalizedResponse(false);
        assertTrue(reachedNext);
        assertEquals("original", result.getBody());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void mixedCaseRuleMethodDoesNotSkipLaterValidation(boolean response) {
        // The first PUT rule matches only /v1/pets. The second matches /v1/pets/sequence.
        var exchange = run(response, "reject", "PUT");
        assertFalse(reachedNext);
        assertEquals(401, exchange.getFinalizedResponse(false).getStatusCode());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rawValidationErrorStopsProcessing(boolean response) {
        var exchange = run(response, "raw");
        assertFalse(reachedNext);
        assertTrue(exchange.hasFailedState());
        assertEquals(401, exchange.getStatusCode());
        var result = exchange.getFinalizedResponse(false);
        assertEquals(401, result.getStatusCode());
        assertEquals("{\"error\":\"invalid context\"}", result.getBody());
        assertEquals("application/json", result.getHeaders().get(HeaderKey.CONTENT_TYPE));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void plainTextValidationErrorKeepsContentType(boolean response) {
        var exchange = run(response, "text");
        assertFalse(reachedNext);
        assertTrue(exchange.hasFailedState());
        var result = exchange.getFinalizedResponse(false);
        assertEquals(403, result.getStatusCode());
        assertEquals("not allowed", result.getBody());
        assertEquals("text/plain", result.getHeaders().get(HeaderKey.CONTENT_TYPE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "redirect", "invalid"})
    void invalidValidationStatusFailsClosed(String body) {
        for (boolean response : List.of(false, true)) {
            var exchange = run(response, body);
            assertFalse(reachedNext);
            assertTrue(exchange.hasFailedState());
            var result = exchange.getFinalizedResponse(false);
            assertEquals(500, result.getStatusCode());
            assertTrue(result.getBody().contains("ERR14004"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rawValidationErrorDefaultsToJson(boolean response) {
        var result = run(response, "default-type").getFinalizedResponse(false);
        assertFalse(reachedNext);
        assertEquals(422, result.getStatusCode());
        assertEquals("{}", result.getBody());
        assertEquals("application/json", result.getHeaders().get(HeaderKey.CONTENT_TYPE));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void serializedStatusTakesPrecedence(boolean response) {
        var result = run(response, "both-formats").getFinalizedResponse(false);
        assertFalse(reachedNext);
        assertEquals(401, result.getStatusCode());
        assertTrue(result.getBody().contains("ERR10001"));
        assertEquals("application/json", result.getHeaders().get(HeaderKey.CONTENT_TYPE));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void serializedErrorPreservesOriginalJson(boolean response) {
        String body = "{\"statusCode\":409,\"severity\":\"ERROR\",\"code\":\"ERR_TEST\","
                + "\"message\":\"bad \\\"value\\\"\",\"custom\":42}";
        var result = run(response, body).getFinalizedResponse(false);
        assertFalse(reachedNext);
        assertEquals(409, result.getStatusCode());
        assertEquals(body, result.getBody());
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 399, 600})
    void serializedErrorRequiresHttpErrorStatus(int code) {
        String body = "{\"statusCode\":" + code + ",\"severity\":\"ERROR\",\"code\":\"ERR_TEST\"}";
        for (boolean response : List.of(false, true)) {
            var exchange = run(response, body);
            assertFalse(reachedNext);
            assertTrue(exchange.hasFailedState());
            var result = exchange.getFinalizedResponse(false);
            assertEquals(500, result.getStatusCode());
            assertTrue(result.getBody().contains("ERR14004"));
        }
    }

    @Test
    void directReplyHonorsContentType() {
        var exchange = run(false, "text-reply");
        assertFalse(reachedNext);
        assertFalse(exchange.hasFailedState());
        var result = exchange.getFinalizedResponse(false);
        assertEquals(200, result.getStatusCode());
        assertEquals("ok", result.getBody());
        assertEquals("text/plain", result.getHeaders().get(HeaderKey.CONTENT_TYPE));
    }

    @Test
    void directResponseSkipsBackendWithoutFailing() {
        var exchange = run(false, "reply");
        assertFalse(reachedNext);
        assertFalse(exchange.hasFailedState());
        var result = exchange.getFinalizedResponse(false);
        assertEquals(202, result.getStatusCode());
        assertEquals("accepted", result.getBody());
        assertEquals("application/json", result.getHeaders().get(HeaderKey.CONTENT_TYPE));
        assertTrue(audited);
        assertTrue(exchange.isRequestComplete());
        assertEquals("value3", result.getHeaders().get("key3"));
        assertEquals("https://example.com", result.getHeaders().get("Access-Control-Allow-Origin"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ruleExceptionStopsChainAndReturnsGenericError(boolean response) {
        var exchange = run(response, "throw");
        assertFalse(reachedNext);
        assertTrue(exchange.hasFailedState());
        var result = exchange.getFinalizedResponse(false);
        assertEquals(500, result.getStatusCode());
        assertTrue(result.getBody().contains("ERR14004"));
        assertFalse(result.getBody().contains("internal rule details"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void changesBothHeaderMaps(boolean response) {
        var exchange = new LightLambdaExchange(new LambdaContext("headers"), null);
        var request = new APIGatewayProxyRequestEvent().withHttpMethod("POST")
                .withPath("/v1/pets/sequence").withBody("existing");
        exchange.setInitialRequest(request);
        var single = Map.of("Source", "current", "Old", "remove", "FIRST", "stale");
        var multi = Map.of("OLD", List.of("remove", "also remove"), "first", List.of("a", "b"),
                "Other", List.of("keep", "both"));
        if (response) {
            exchange.getFinalizedRequest(false);
            var backend = new APIGatewayProxyResponseEvent().withStatusCode(200).withBody("existing")
                    .withHeaders(single).withMultiValueHeaders(multi);
            exchange.setInitialResponse(backend);
            new ResponseTransformerMiddleware("reqtrans_test").execute(exchange);
            single = backend.getHeaders();
            multi = backend.getMultiValueHeaders();
        } else {
            request.setHeaders(single);
            request.setMultiValueHeaders(multi);
            new RequestTransformerMiddleware("reqtrans_test").execute(exchange);
            single = request.getHeaders();
            multi = request.getMultiValueHeaders();
        }
        assertEquals(Map.of("Source", "current", "First", "current"), single);
        assertEquals(Map.of("First", List.of("current"), "Other", List.of("keep", "both")), multi);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void removesMultiValueOnlyHeaders(boolean response) {
        var exchange = new LightLambdaExchange(new LambdaContext("remove"), null);
        var request = new APIGatewayProxyRequestEvent().withHttpMethod("POST")
                .withPath("/v1/pets/sequence").withBody("remove");
        exchange.setInitialRequest(request);
        var multi = Map.of("OLD", List.of("one"), "Old", List.of("two"), "Other", List.of("keep"));
        if (response) {
            exchange.getFinalizedRequest(false);
            var backend = new APIGatewayProxyResponseEvent().withStatusCode(200)
                    .withBody("remove").withMultiValueHeaders(multi);
            exchange.setInitialResponse(backend);
            new ResponseTransformerMiddleware("reqtrans_test").execute(exchange);
            assertNull(backend.getHeaders());
            assertEquals(Map.of("Other", List.of("keep")), backend.getMultiValueHeaders());
        } else {
            request.setHeaders(null);
            request.setMultiValueHeaders(multi);
            new RequestTransformerMiddleware("reqtrans_test").execute(exchange);
            assertNull(request.getHeaders());
            assertEquals(Map.of("Other", List.of("keep")), request.getMultiValueHeaders());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void queryReplacementDropsStaleParameters(boolean multi) {
        var exchange = new LightLambdaExchange(new LambdaContext("query"), null);
        var request = new APIGatewayProxyRequestEvent().withHttpMethod("POST")
                .withPath("/v1/pets/sequence").withBody("query")
                .withQueryStringParameters(Map.of("limit", "1", "old", "drop"));
        if (multi) request.setMultiValueQueryStringParameters(Map.of("limit", List.of("1", "3"), "old", List.of("drop")));
        exchange.setInitialRequest(request);
        new RequestTransformerMiddleware("reqtrans_test").execute(exchange);
        assertEquals(Map.of("limit", "2", "new", "value"), request.getQueryStringParameters());
        assertEquals(multi ? Map.of("limit", List.of("2"), "new", List.of("value")) : null,
                request.getMultiValueQueryStringParameters());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesUntouchedQueriesAndSeparatesRouteVariables(boolean hasMulti) {
        var request = new APIGatewayProxyRequestEvent().withHttpMethod("POST")
                .withPath("/v1/pets/sequence").withBody("mixed-query")
                .withPathParameters(Map.of("pet", "route", "both", "path"))
                .withQueryStringParameters(new java.util.HashMap<>(Map.of(
                        "pet", "route", "both", "path", "tag", "b", "limit", "1", "drop", "old")));
        if (hasMulti) {
            request.setMultiValueQueryStringParameters(Map.of(
                    "tag", List.of("a", "b"), "limit", List.of("0", "1"),
                    "both", List.of("query"), "drop", List.of("old")));
        }
        var exchange = new LightLambdaExchange(new LambdaContext("query"), null);
        exchange.setInitialRequest(request);
        new RequestTransformerMiddleware("reqtrans_test").execute(exchange);
        var multi = request.getMultiValueQueryStringParameters();
        var single = request.getQueryStringParameters();
        assertNotNull(multi);
        assertAll(
                () -> assertEquals(hasMulti ? List.of("a", "b") : List.of("b"), multi.get("tag")),
                () -> assertEquals(List.of("2"), multi.get("limit")),
                () -> assertFalse(multi.containsKey("drop")),
                () -> assertFalse(multi.containsKey("pet")),
                () -> assertEquals("route", single.get("pet")),
                () -> assertEquals(hasMulti ? List.of("query") : null, multi.get("both")),
                () -> assertEquals(List.of("1", "2", "2"), multi.get("ids")),
                () -> assertEquals("2", single.get("ids")));
    }
}
