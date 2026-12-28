package com.networknt.aws.lambda.handler;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.chain.Chain;
import com.networknt.aws.lambda.handler.middleware.RoutedBody;
import com.networknt.aws.lambda.handler.middleware.router.LambdaRouterMiddleware;
import com.networknt.aws.lambda.handler.middleware.sanitizer.SanitizerMiddleware;
import com.networknt.aws.lambda.handler.middleware.specification.OpenApiMiddleware;
import com.networknt.aws.lambda.handler.middleware.token.TokenMiddleware;
import com.networknt.aws.lambda.handler.middleware.transformer.RequestTransformerMiddleware;
import com.networknt.aws.lambda.handler.middleware.validator.ValidatorMiddleware;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.networknt.client.oauth.Jwt;
import com.networknt.monad.Result;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RoutedEncodingTest {
    private APIGatewayProxyRequestEvent request(String encoding) {
        return new APIGatewayProxyRequestEvent().withPath("/v1/pets").withHttpMethod("POST")
                .withHeaders(new HashMap<>(Map.of(HeaderKey.SERVICE_ID, "fixture", "Content-Type", "application/json",
                        "content-encoding", encoding, "X-Traceability-Id", "test")))
                .withBody("H4sIAAAAAAACA6uuBQBDv6ajAgAAAA==").withIsBase64Encoded(true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"gzip", "GZip", "br", "deflate", "identity, gzip"})
    void unsupportedEncodingStopsBeforeCredentialsAndRouting(String encoding) {
        var chain = new Chain();
        chain.addChainable(new OpenApiMiddleware());
        chain.addChainable(new SanitizerMiddleware());
        chain.addChainable(new ValidatorMiddleware());
        chain.addChainable(new TokenMiddleware() {
            @Override
            public Result<Jwt> getJwtToken(String id) {
                return fail("unexpected token acquisition");
            }
        });
        chain.addChainable(new LambdaRouterMiddleware() {
            @Override
            protected String resolveHost(String id) {
                return fail("unexpected HTTP route");
            }
        });
        chain.setFinalized(true);
        var exchange = new LightLambdaExchange(new LambdaContext("encoding"), chain);
        exchange.setInitialRequest(request(encoding));
        exchange.executeChain();
        var response = exchange.getFinalizedResponse(false);
        assertEquals(415, response.getStatusCode(), response.getBody());
        assertTrue(response.getBody().contains("UNSUPPORTED_CONTENT_ENCODING"));
    }

    @Test
    void onlyCheckBeforeRulesThatReadTheBody() {
        var transformer = new RequestTransformerMiddleware("reqtrans_test");
        var exchange = new LightLambdaExchange(new LambdaContext("encoding"), null);
        var event = request("gzip").withHttpMethod("PATCH").withPath("/v1/pets/unmatched");
        exchange.setInitialRequest(event);
        assertEquals(200, transformer.execute(exchange).getStatusCode());
        event.setPath("/v1/pets/sequence");
        assertEquals(415, transformer.execute(exchange).getStatusCode());
    }

    @Test
    void checksMultiValueHeadersAndPlainEvents() {
        var event = request("identity").withBody("{}").withIsBase64Encoded(false);
        event.getHeaders().put("Content-Type", "application/problem+json; charset=utf-8");
        event.setMultiValueHeaders(Map.of("Content-Encoding", List.of("identity", "gzip")));
        assertEquals(415, RoutedBody.decodeJson(event).getStatusCode());
    }

    @Test
    void identityJsonAndOpaqueBodiesKeepTheirExistingBehavior() {
        var event = request("Identity").withBody("e30=");
        assertNull(RoutedBody.decodeJson(event));
        assertEquals("{}", event.getBody());
        var binary = request("gzip");
        binary.getHeaders().put("Content-Type", "application/octet-stream");
        assertNull(RoutedBody.decodeJson(binary));
        assertTrue(binary.getIsBase64Encoded());
    }
}
