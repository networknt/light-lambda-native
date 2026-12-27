package com.networknt.aws.lambda.middleware.transformer;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.chain.Chain;
import com.networknt.aws.lambda.handler.middleware.transformer.ResponseTransformerMiddleware;
import com.networknt.rule.RuleExecutor;
import com.networknt.service.SingletonServiceFactory;
import com.networknt.status.Status;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MissingRuleExecutorTest {
    @Test
    void missingExecutorReplacesPendingResponseOnlyOnConfiguredPaths() {
        var executor = SingletonServiceFactory.getBean(RuleExecutor.class);
        try {
            SingletonServiceFactory.setBean(RuleExecutor.class.getName(), null);
            var outside = run("/other");
            assertFalse(outside.hasFailedState());
            assertEquals("backend", outside.getFinalizedResponse(false).getBody());

            var exchange = run("/v1/pets/sequence");
            assertTrue(exchange.hasFailedState());
            assertTrue(exchange.isChainStopped());
            var response = exchange.getFinalizedResponse(false);
            assertEquals(new Status("ERR11406", RuleExecutor.class.getName()).getStatusCode(), response.getStatusCode());
            assertTrue(response.getBody().contains("ERR11406"));
            assertFalse(response.getBody().contains("backend"));
        } finally {
            SingletonServiceFactory.setBean(RuleExecutor.class.getName(), executor);
        }
    }

    private LightLambdaExchange run(String path) {
        var chain = new Chain();
        chain.addChainable(new ResponseTransformerMiddleware("reqtrans_test"));
        chain.setFinalized(true);
        var exchange = new LightLambdaExchange(new LambdaContext("missing"), chain);
        exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withPath(path).withHttpMethod("POST"));
        exchange.getFinalizedRequest(false);
        exchange.setInitialResponse(new APIGatewayProxyResponseEvent().withStatusCode(200).withBody("backend"));
        exchange.executeChain();
        return exchange;
    }
}
