package com.networknt.aws.lambda.middleware.transformer;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.middleware.transformer.RequestTransformerMiddleware;
import com.networknt.aws.lambda.handler.middleware.transformer.ResponseTransformerMiddleware;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class EncodedTransformerBodyTest {
    private String encoded(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void validationSeesDecodedTextWithoutChangingOriginal(boolean response) {
        var exchange = new LightLambdaExchange(new LambdaContext("validation"), null);
        var request = new APIGatewayProxyRequestEvent().withPath("/v1/pets/sequence").withHttpMethod("POST")
                .withBody(encoded("reject")).withIsBase64Encoded(true);
        exchange.setInitialRequest(request);
        if (response) {
            exchange.getFinalizedRequest(false);
            var backend = new APIGatewayProxyResponseEvent().withStatusCode(200)
                    .withBody(encoded("reject")).withIsBase64Encoded(true);
            exchange.setInitialResponse(backend);
            assertEquals(401, new ResponseTransformerMiddleware("reqtrans_test").execute(exchange).getStatusCode());
            assertEquals(encoded("reject"), backend.getBody());
            assertTrue(backend.getIsBase64Encoded());
        } else {
            assertEquals(401, new RequestTransformerMiddleware("reqtrans_test").execute(exchange).getStatusCode());
        }
        assertEquals(encoded("reject"), request.getBody());
        assertTrue(request.getIsBase64Encoded());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replacementIsPlainTextForNextRuleAndRecipient(boolean response) {
        var exchange = new LightLambdaExchange(new LambdaContext("replacement"), null);
        var request = new APIGatewayProxyRequestEvent().withPath("/v1/pets/sequence").withHttpMethod("POST")
                .withBody(encoded("original")).withIsBase64Encoded(true);
        exchange.setInitialRequest(request);
        if (response) {
            exchange.getFinalizedRequest(false);
            var backend = new APIGatewayProxyResponseEvent().withStatusCode(200)
                    .withBody(encoded("original")).withIsBase64Encoded(true);
            exchange.setInitialResponse(backend);
            new ResponseTransformerMiddleware("reqtrans_test").execute(exchange);
            assertEquals("changed-one", backend.getBody());
            assertFalse(backend.getIsBase64Encoded());
        } else {
            new RequestTransformerMiddleware("reqtrans_test").execute(exchange);
            assertEquals("changed-one", request.getBody());
            assertFalse(request.getIsBase64Encoded());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void malformedBase64FailsBeforeRulesRun(boolean response) {
        var exchange = new LightLambdaExchange(new LambdaContext("malformed"), null);
        var request = new APIGatewayProxyRequestEvent().withPath("/v1/pets/sequence").withHttpMethod("POST")
                .withBody("invalid!").withIsBase64Encoded(true);
        exchange.setInitialRequest(request);
        if (response) {
            exchange.getFinalizedRequest(false);
            exchange.setInitialResponse(new APIGatewayProxyResponseEvent().withStatusCode(200).withBody("original"));
            assertEquals("ERR14004", new ResponseTransformerMiddleware("reqtrans_test").execute(exchange).getCode());
            assertTrue(exchange.isChainStopped());
        } else {
            assertEquals("ERR14004", new RequestTransformerMiddleware("reqtrans_test").execute(exchange).getCode());
        }
    }
}
