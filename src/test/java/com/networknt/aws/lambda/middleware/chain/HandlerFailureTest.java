package com.networknt.aws.lambda.middleware.chain;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.LambdaHandler;
import com.networknt.aws.lambda.handler.chain.Chain;
import com.networknt.aws.lambda.handler.middleware.cors.RequestCorsMiddleware;
import com.networknt.aws.lambda.handler.middleware.cors.ResponseCorsMiddleware;
import com.networknt.aws.lambda.handler.middleware.security.ApiKeyMiddleware;
import com.networknt.aws.lambda.handler.middleware.security.BasicAuthMiddleware;
import com.networknt.aws.lambda.handler.middleware.security.JwtVerifyMiddleware;
import com.networknt.aws.lambda.handler.middleware.security.SwtVerifyMiddleware;
import com.networknt.aws.lambda.handler.middleware.security.UnifiedSecurityMiddleware;
import com.networknt.status.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class HandlerFailureTest {
    private boolean reachedBackend;
    private boolean reachedLastHandler;

    private abstract static class EnabledHandler implements LambdaHandler {
        @Override
        public boolean isEnabled() {
            return true;
        }
    }

    private final LambdaHandler backend = new EnabledHandler() {
        @Override
        public Status execute(LightLambdaExchange exchange) {
            reachedBackend = true;
            exchange.getFinalizedRequest(false);
            exchange.setInitialResponse(new APIGatewayProxyResponseEvent().withStatusCode(200)
                    .withBody("backend body").withHeaders(Map.of("X-Backend", "internal")));
            return successMiddlewareStatus();
        }
    };

    private LightLambdaExchange run(APIGatewayProxyRequestEvent request, LambdaHandler... handlers) {
        var chain = new Chain();
        for (var handler : handlers) {
            chain.addChainable(handler);
        }
        chain.addChainable(new EnabledHandler() {
            @Override
            public Phase phase() {
                return Phase.RESPONSE;
            }

            @Override
            public Status execute(LightLambdaExchange exchange) {
                reachedLastHandler = true;
                return successMiddlewareStatus();
            }
        });
        chain.setFinalized(true);
        var exchange = new LightLambdaExchange(new LambdaContext("handler-failure"), chain);
        exchange.setInitialRequest(request);
        exchange.executeChain();
        return exchange;
    }

    private APIGatewayProxyRequestEvent request() {
        return new APIGatewayProxyRequestEvent().withHttpMethod("GET").withPath("/v2/pets");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void exceptionStopsChainAndReplacesAnyBackendResponse(boolean responsePhase) {
        var throwing = new EnabledHandler() {
            @Override
            public Status execute(LightLambdaExchange exchange) {
                throw new IllegalStateException("private details");
            }
        };
        var exchange = responsePhase ? run(request(), backend, throwing) : run(request(), throwing, backend);
        assertEquals(responsePhase, reachedBackend);
        assertFalse(reachedLastHandler);
        assertTrue(exchange.hasFailedState());
        assertEquals(500, exchange.getStatusCode());
        var response = exchange.getFinalizedResponse(false);
        assertEquals(500, response.getStatusCode());
        assertTrue(response.getBody().contains("ERR14004"));
        assertFalse(response.getBody().contains("private details"));
        assertFalse(response.getBody().contains("backend body"));
        assertFalse(response.getHeaders().containsKey("X-Backend"));
    }

    @Test
    void nullHeadersReturnMissingTokenWithoutCallingBackend() {
        var exchange = run(request(), new RequestCorsMiddleware(),
                new UnifiedSecurityMiddleware("unified-security-review"), backend);
        assertFalse(reachedBackend);
        assertFalse(reachedLastHandler);
        assertTrue(exchange.hasFailedState());
        var response = exchange.getFinalizedResponse(false);
        assertEquals(401, response.getStatusCode());
        assertTrue(response.getBody().contains("ERR10002"));
        assertTrue(response.getHeaders().containsValue("Basic realm=\"Default Realm\""));
    }

    @Test
    void standaloneSecurityHandlersTreatNullHeadersAsMissingCredentials() {
        var exchange = new LightLambdaExchange(new LambdaContext("missing-headers"), null);
        exchange.setInitialRequest(request().withPath("/test1"));
        assertEquals("ERR10002", new JwtVerifyMiddleware().execute(exchange).getCode());
        assertEquals("ERR10002", new SwtVerifyMiddleware().execute(exchange).getCode());
        assertEquals("ERR10075", new ApiKeyMiddleware("apikey-missing-headers").execute(exchange).getCode());
        assertEquals("ERR10002", new BasicAuthMiddleware("basic-auth-memory").execute(exchange).getCode());
    }

    @Test
    void absentOriginLeavesOrdinaryResponseAlone() {
        var exchange = run(request(), new RequestCorsMiddleware(), backend, new ResponseCorsMiddleware());
        assertTrue(reachedBackend);
        assertTrue(reachedLastHandler);
        assertFalse(exchange.hasFailedState());
        assertEquals("backend body", exchange.getFinalizedResponse(false).getBody());
    }

    @Test
    void answeredPreflightSkipsBackendAndRunsResponseHandlers() {
        var event = request().withHttpMethod("OPTIONS").withHeaders(Map.of(
                "origin", "https://abc.com", "Access-Control-Request-Method", "GET"));
        var exchange = run(event, new RequestCorsMiddleware(), backend, new ResponseCorsMiddleware());
        assertFalse(reachedBackend);
        assertTrue(reachedLastHandler);
        assertFalse(exchange.hasFailedState());
        var response = exchange.getFinalizedResponse(false);
        assertEquals(200, response.getStatusCode());
        assertEquals("https://abc.com", response.getHeaders().get("Access-Control-Allow-Origin"));
        assertTrue(response.getHeaders().get("Access-Control-Allow-Methods").contains("GET"));
    }
}
