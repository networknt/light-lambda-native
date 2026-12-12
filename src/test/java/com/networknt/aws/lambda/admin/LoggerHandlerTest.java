package com.networknt.aws.lambda.admin;

import ch.qos.logback.classic.Logger;
import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.TestUtils;
import com.networknt.aws.lambda.handler.Handler;
import com.networknt.aws.lambda.handler.chain.Chain;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.app.LambdaApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.util.SetSystemProperty;
import org.slf4j.LoggerFactory;

@SetSystemProperty(key = "light_4j_config_password", value = "light")
public class LoggerHandlerTest {
    @Test
    void testGetLogger() {
        APIGatewayProxyRequestEvent requestEvent = TestUtils.createTestRequestEvent();
        requestEvent.setPath("/adm/logger");
        requestEvent.setHttpMethod("GET");
        LambdaApp lambdaApp = new LambdaApp();
        Chain chain = Handler.getChain(requestEvent);
        Context lambdaContext = new LambdaContext("1");
        LightLambdaExchange exchange = new LightLambdaExchange(lambdaContext, chain);
        exchange.setInitialRequest(requestEvent);
        APIGatewayProxyResponseEvent responseEvent = lambdaApp.handleRequest(requestEvent, lambdaContext);
        System.out.println(responseEvent.toString());

    }

    @Test
    void testSetLogger() {
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        Logger networknt = (Logger) LoggerFactory.getLogger("com.networknt");
        var previousRootLevel = root.getLevel();
        var previousNetworkntLevel = networknt.getLevel();
        try {
            APIGatewayProxyRequestEvent requestEvent = TestUtils.createTestRequestEvent();
            requestEvent.setPath("/adm/logger");
            requestEvent.setHttpMethod("POST");
            requestEvent.setBody("[{\"name\":\"ROOT\",\"level\":\"INFO\"},{\"name\":\"com.networknt\",\"level\":\"INFO\"}]");
            LambdaApp lambdaApp = new LambdaApp();
            Chain chain = Handler.getChain(requestEvent);
            Context lambdaContext = new LambdaContext("1");
            LightLambdaExchange exchange = new LightLambdaExchange(lambdaContext, chain);
            exchange.setInitialRequest(requestEvent);
            APIGatewayProxyResponseEvent responseEvent = lambdaApp.handleRequest(requestEvent, lambdaContext);
            System.out.println(responseEvent.toString());
        } finally {
            root.setLevel(previousRootLevel);
            networknt.setLevel(previousNetworkntLevel);
        }
    }
}
