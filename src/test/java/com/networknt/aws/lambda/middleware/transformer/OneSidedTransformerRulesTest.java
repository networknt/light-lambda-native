package com.networknt.aws.lambda.middleware.transformer;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.TestUtils;
import com.networknt.aws.lambda.handler.middleware.transformer.RequestTransformerMiddleware;
import com.networknt.aws.lambda.handler.middleware.transformer.ResponseTransformerMiddleware;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import static com.networknt.aws.lambda.handler.LambdaHandler.SUCCESS_LAMBDA_HANDLER_RETURN;
import static org.junit.jupiter.api.Assertions.assertEquals;

@Isolated
class OneSidedTransformerRulesTest {
    private LightLambdaExchange options(String path) {
        var request = TestUtils.createTestRequestEvent();
        request.setPath(path);
        request.setHttpMethod("OPTIONS");
        request.setBody("{}");
        var exchange = new LightLambdaExchange(new LambdaContext("one-sided-rules"), null);
        exchange.setInitialRequest(request);
        return exchange;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void requestSkipsResponseOnlyRules(boolean debug) {
        var exchange = options("/v1/pets");
        var transformer = new RequestTransformerMiddleware("reqtrans_test");
        var logger = (Logger) LoggerFactory.getLogger(RequestTransformerMiddleware.class);
        var previous = logger.getLevel();
        try {
            logger.setLevel(debug ? Level.DEBUG : Level.INFO);
            assertEquals(SUCCESS_LAMBDA_HANDLER_RETURN, transformer.execute(exchange).getCode());
            assertEquals("{}", exchange.getRequest().getBody());
        } finally {
            logger.setLevel(previous);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void responseSkipsRequestOnlyRules(boolean debug) {
        var exchange = options("/v2/pets");
        exchange.setInitialResponse(new APIGatewayProxyResponseEvent().withStatusCode(202).withBody("{}"));
        // Both transformers must apply to the test paths, including /v2/pets.
        var transformer = new ResponseTransformerMiddleware("reqtrans_test");
        var logger = (Logger) LoggerFactory.getLogger(ResponseTransformerMiddleware.class);
        var previous = logger.getLevel();
        try {
            logger.setLevel(debug ? Level.DEBUG : Level.INFO);
            assertEquals(SUCCESS_LAMBDA_HANDLER_RETURN, transformer.execute(exchange).getCode());
            assertEquals(202, exchange.getResponse().getStatusCode());
            assertEquals("{}", exchange.getResponse().getBody());
        } finally {
            logger.setLevel(previous);
        }
    }
}
