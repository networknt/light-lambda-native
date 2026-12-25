package com.networknt.aws.lambda.handler.middleware.proxy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;

import static org.junit.jupiter.api.Assertions.*;

class DuplicateProxyRouteTest {
    @ParameterizedTest
    @CsvSource({
            "/users/{id}, /users/{id}, false",
            "users/{id}, /users/{id}, false",
            "/users/{id}, users/{id}, true",
            "users/{id}, users/{id}, true"
    })
    void duplicateFunctions(String first, String second, boolean rejects) {
        var functions = new LinkedHashMap<String, String>();
        // Different method casing keeps identical paths distinct until registration.
        functions.put(first + "@GET", "first");
        functions.put(second + "@get", "second");
        if (rejects) {
            var error = assertThrows(RuntimeException.class, () -> new LambdaProxyMiddleware(functions));
            assertTrue(error.getMessage().contains("Cannot add path template"));
            return;
        }

        var logger = (Logger) LoggerFactory.getLogger(LambdaProxyMiddleware.class);
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            var proxy = new LambdaProxyMiddleware(functions);
            assertEquals("first", proxy.resolveFunctionName("/users/42", "get"));
            assertTrue(logs.list.stream().anyMatch(event -> event.getLevel() == Level.WARN
                    && event.getFormattedMessage().contains("get /users/{id}")));
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }
}
