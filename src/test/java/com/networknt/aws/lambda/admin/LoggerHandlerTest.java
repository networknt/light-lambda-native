package com.networknt.aws.lambda.admin;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.TestUtils;
import com.networknt.aws.lambda.app.LambdaApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.util.SetSystemProperty;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

@SetSystemProperty(key = "light_4j_config_password", value = "light")
public class LoggerHandlerTest {
    @Test
    void testGetLogger() {
        APIGatewayProxyRequestEvent requestEvent = TestUtils.createTestRequestEvent();
        requestEvent.setPath("/adm/logger");
        requestEvent.setHttpMethod("GET");
        requestEvent.setBody(null);
        requestEvent.setIsBase64Encoded(false);
        LambdaApp lambdaApp = new LambdaApp();
        Context lambdaContext = new LambdaContext("1");
        APIGatewayProxyResponseEvent responseEvent = lambdaApp.handleRequest(requestEvent, lambdaContext);
        assertEquals(200, responseEvent.getStatusCode(), responseEvent::toString);

    }

    @Test
    void testSetLogger() {
        var originalLevels = new LinkedHashMap<Logger, Level>();
        for (String name : new String[]{Logger.ROOT_LOGGER_NAME, "com.networknt"}) {
            Logger logger = (Logger) LoggerFactory.getLogger(name);
            originalLevels.put(logger, logger.getLevel());
        }
        try {
            originalLevels.keySet().forEach(logger -> logger.setLevel(Level.DEBUG));
            APIGatewayProxyRequestEvent requestEvent = TestUtils.createTestRequestEvent();
            requestEvent.setPath("/adm/logger");
            requestEvent.setHttpMethod("POST");
            requestEvent.setIsBase64Encoded(false);
            requestEvent.setBody(originalLevels.keySet().stream()
                    .map(logger -> """
                            {"name":"%s","level":"INFO"}""".formatted(logger.getName()))
                    .collect(Collectors.joining(",", "[", "]")));
            LambdaApp lambdaApp = new LambdaApp();
            Context lambdaContext = new LambdaContext("1");
            APIGatewayProxyResponseEvent responseEvent = lambdaApp.handleRequest(requestEvent, lambdaContext);
            assertEquals(200, responseEvent.getStatusCode(), responseEvent::toString);
            originalLevels.keySet().forEach(logger -> assertEquals(Level.INFO, logger.getLevel(), logger.getName()));
        } finally {
            originalLevels.forEach(Logger::setLevel);
        }
    }
}
