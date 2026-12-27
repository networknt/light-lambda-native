package com.networknt.aws.lambda.middleware.header;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.middleware.correlation.CorrelationMiddleware;
import com.networknt.aws.lambda.handler.middleware.cors.ResponseCorsMiddleware;
import com.networknt.aws.lambda.handler.middleware.header.HeaderMaps;
import com.networknt.aws.lambda.handler.middleware.header.RequestHeaderMiddleware;
import com.networknt.aws.lambda.handler.middleware.header.ResponseHeaderMiddleware;
import com.networknt.aws.lambda.handler.middleware.token.TokenMiddleware;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.networknt.client.oauth.Jwt;
import com.networknt.config.Config;
import com.networknt.correlation.CorrelationConfig;
import com.networknt.monad.Result;
import com.networknt.monad.Success;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.util.DefaultLocale;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class HeaderWriterTest {
    private LightLambdaExchange exchange() {
        var exchange = new LightLambdaExchange(new LambdaContext("headers"), null);
        exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withPath("/v1/pets"));
        return exchange;
    }

    private APIGatewayProxyResponseEvent response(LightLambdaExchange exchange) {
        exchange.getFinalizedRequest(false);
        var response = new APIGatewayProxyResponseEvent().withStatusCode(200);
        exchange.setInitialResponse(response);
        return response;
    }

    @Test
    void missingGlobalSectionStillAllowsPathRules() {
        String name = "path-only-header";
        Config.getInstance().putInConfigCache(name, Map.of("enabled", true, "pathPrefixHeader", Map.of(
                "/v1", Map.of("request", Map.of("update", Map.of("X-In", "in")),
                        "response", Map.of("update", Map.of("X-Out", "out"))))));
        var exchange = exchange();
        new RequestHeaderMiddleware(name).execute(exchange);
        assertEquals("in", exchange.getRequest().getHeaders().get("X-In"));
        var response = response(exchange);
        new ResponseHeaderMiddleware(name).execute(exchange);
        assertEquals(Map.of("X-Out", "out"), response.getHeaders());
        assertNull(response.getMultiValueHeaders());
    }

    @Test
    void missingResponseSectionAndNoHeadersIsANoOp() {
        Config.getInstance().putInConfigCache("request-only-header", Map.of("enabled", true, "request", Map.of()));
        var exchange = exchange();
        var response = response(exchange);
        new ResponseHeaderMiddleware("request-only-header").execute(exchange);
        assertNull(response.getHeaders());
        assertNull(response.getMultiValueHeaders());
    }

    @Test
    void addsGlobalAndPathUpdatesToHeaderlessResponse() {
        var exchange = exchange();
        var response = response(exchange);
        new ResponseHeaderMiddleware("header_test").execute(exchange);
        assertEquals("value3", response.getHeaders().get("key3"));
        assertEquals("valueC", response.getHeaders().get("keyC"));
        assertNull(response.getMultiValueHeaders());
    }

    @Test
    @DefaultLocale("tr-TR")
    void collapsesCaseVariantsAndRemovesNullUpdates() {
        var maps = HeaderMaps.copyOf(Map.of("X-ID", "a", "x-id", "b", "Gone", "old"),
                Map.of("X-Id", List.of("c"), "gone", List.of("stale")));
        maps.apply(null, Map.of("x-Id", "new"));
        maps.apply(null, Collections.singletonMap("GONE", null));
        assertEquals(1, maps.single().size());
        assertEquals(maps.single().keySet(), maps.multi().keySet());
        String name = maps.single().keySet().iterator().next();
        assertEquals("new", maps.single().get(name));
        assertEquals(List.of("new"), maps.multi().get(name));
    }

    @Test
    void corsOverridesEarlierHeaderRuleInBothMaps() {
        String name = "Access-Control-Allow-Origin";
        Config.getInstance().putInConfigCache("cors-header", Map.of("response",
                Map.of("update", Map.of(name, "https://old.example"))));
        var exchange = exchange();
        exchange.getRequest().setHeaders(Map.of("Origin", "https://example.com"));
        var response = response(exchange);
        response.setHeaders(new HashMap<>());
        response.setMultiValueHeaders(Map.of());
        new ResponseHeaderMiddleware("cors-header").execute(exchange);
        new ResponseCorsMiddleware().execute(exchange);
        assertEquals(Map.of(name, "https://example.com"), response.getHeaders());
        assertEquals(Map.of(name, List.of("https://example.com")), response.getMultiValueHeaders());
    }

    @Test
    void generatedCorrelationIdReplacesStaleRepeatedValue() {
        var config = CorrelationConfig.load();
        boolean previous = config.isAutogenCorrelationID();
        var exchange = exchange();
        var request = exchange.getRequest();
        request.setMultiValueHeaders(Map.of(HeaderKey.CORRELATION, List.of("stale")));
        try {
            config.setAutogenCorrelationID(true);
            new CorrelationMiddleware().execute(exchange);
            String id = request.getHeaders().get(HeaderKey.CORRELATION);
            assertNotNull(id);
            assertEquals(List.of(id), request.getMultiValueHeaders().get(HeaderKey.CORRELATION));
        } finally {
            config.setAutogenCorrelationID(previous);
            org.slf4j.MDC.remove(com.networknt.aws.lambda.utility.LoggerKey.CORRELATION);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void clientTokenUpdatesBothMaps(boolean subject) {
        var exchange = exchange();
        var request = exchange.getRequest();
        request.getHeaders().put(HeaderKey.SERVICE_ID, "fixture");
        if (subject) request.getHeaders().put(HeaderKey.AUTHORIZATION, "Bearer subject");
        String target = subject ? HeaderKey.SCOPE_TOKEN : HeaderKey.AUTHORIZATION;
        request.setMultiValueHeaders(Map.of(target, List.of("stale")));
        new TokenMiddleware("token_test") {
            @Override
            public Result<Jwt> getJwtToken(String serviceId) {
                var jwt = new Jwt();
                jwt.setJwt("fixture");
                return Success.of(jwt);
            }
        }.execute(exchange);
        assertEquals("Bearer fixture", request.getHeaders().get(target));
        assertEquals(List.of("Bearer fixture"), request.getMultiValueHeaders().get(target));
        if (subject) assertEquals("Bearer subject", request.getHeaders().get(HeaderKey.AUTHORIZATION));
    }
}
