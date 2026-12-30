package com.networknt.aws.lambda.middleware.audit;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.chain.Chain;
import com.networknt.aws.lambda.handler.middleware.audit.AuditMiddleware;
import com.networknt.config.Config;
import com.networknt.config.JsonMapper;
import com.networknt.utility.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class MaskedBodiesTest {
    @Test
    void nullTargetDoesNotDiscardAnotherMaskedField() {
        var log = audit("application/json", "{\"password\":\"fixture-secret\",\"private\":null}", true);
        for (String key : List.of("requestBody", "responseBody")) {
            var body = JsonMapper.string2Map((String) log.get(key));
            assertTrue(body.containsKey("private"));
            assertNull(body.get("private"));
            assertTrue(body.get("password").toString().matches("\\*+"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"123456789012345", "12.34", "true", "{\"secret\":\"fixture\"}"})
    void omitsPartiallyMaskedJson(String value) {
        var log = audit("application/json", "{\"password\":\"fixture-secret\",\"private\":" + value + "}", true);
        for (String key : List.of("requestBody", "responseBody")) assertEquals("[body omitted]", log.get(key));
    }

    @ParameterizedTest
    @ValueSource(strings = {"12345678901234", "12.34", "false", "{\"secret\":\"fixture\"}"})
    void omitsBodyWithUnsupportedElementInMatchedArray(String value) {
        var log = audit("application/json", "{\"password\":\"fixture-secret\",\"private\":[\"abc\"," + value + "]}", true);
        for (String key : List.of("requestBody", "responseBody")) assertEquals("[body omitted]", log.get(key));
    }

    @Test
    void masksSupportedArrayElements() {
        var log = audit("application/json", "{\"password\":\"fixture-secret\",\"private\":[\"abc\",12]}", true);
        for (String key : List.of("requestBody", "responseBody")) {
            var body = JsonMapper.string2Map((String) log.get(key));
            assertEquals(List.of("***", "**"), body.get("private"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "application/x-www-form-urlencoded", "application/jsonp", "textual/foo",
            "application/xml-extra", "application/octet-stream", "application/json"})
    void omitsUnsupportedOrMalformedContent(String type) {
        var log = audit(type, "password=fixture-secret", true);
        for (String key : List.of("requestBody", "responseBody")) assertEquals("[body omitted]", log.get(key));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Application/JSON; charset=UTF-8", "application/problem+json", "APPLICATION/VND.API+JSON"})
    void masksStructuredJson(String type) {
        var log = audit(type, "{\"password\":\"fixture-secret\",\"id\":7}", true);
        for (String key : List.of("requestBody", "responseBody")) {
            var body = JsonMapper.string2Map((String) log.get(key));
            assertEquals(7, body.get("id"));
            assertTrue(body.get("password").toString().matches("\\*+"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Text/Plain; charset=utf-8", "Application/XML"})
    void masksText(String type) {
        var log = audit(type, "id=7 fixture-secret", true);
        for (String key : List.of("requestBody", "responseBody")) assertEquals("id=7 [redacted]", log.get(key));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "application/x-www-form-urlencoded", "application/problem+json"})
    void retainsConfiguredRawLoggingWhenMaskingIsDisabled(String type) {
        var log = audit(type, "fixture-secret", false);
        for (String key : List.of("requestBody", "responseBody")) assertEquals("fixture-secret", log.get(key));
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json", "text/plain"})
    void omitsBodyWhenNoMaskMatches(String type) {
        var log = audit(type, "{ \"other\": \"unchanged\" }", true);
        for (String key : List.of("requestBody", "responseBody")) assertEquals("[body omitted]", log.get(key));
    }

    private Map<String, Object> audit(String type, String body, boolean mask) {
        var config = Config.getInstance();
        var previous = config.getJsonMapConfig("audit");
        Logger logger = (Logger) LoggerFactory.getLogger(Constants.AUDIT_LOGGER);
        var level = logger.getLevel();
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            logger.setLevel(Level.INFO);
            config.clearConfigCache("audit");
            config.putInConfigCache("audit", Map.of("enabled", true, "mask", mask, "statusCode", true,
                    "headers", List.of(), "audit", List.of("requestBody", "responseBody"),
                    "requestBodyMaxSize", 512, "responseBodyMaxSize", 512));
            var chain = new Chain();
            chain.addChainable(new AuditMiddleware());
            chain.setFinalized(true);
            var exchange = new LightLambdaExchange(new LambdaContext("audit"), chain);
            var request = new APIGatewayProxyRequestEvent().withPath("/test").withHttpMethod("POST").withBody(body);
            var response = new APIGatewayProxyResponseEvent().withStatusCode(200).withBody(body);
            if (!type.isEmpty()) {
                request.setHeaders(Map.of("content-type", type));
                response.setHeaders(Map.of("CONTENT-TYPE", type));
            }
            exchange.setInitialRequest(request);
            if (mask) exchange.addAttachment(AuditMiddleware.AUDIT_ATTACHMENT_KEY,
                    Map.of("requestBody", body, "responseBody", body));
            exchange.setDirectResponse(response);
            exchange.executeChain();
            assertSame(response, exchange.getFinalizedResponse(false));
            assertEquals(1, events.list.size());
            String message = events.list.get(0).getFormattedMessage();
            if (mask) assertFalse(message.contains("fixture-secret"));
            return JsonMapper.string2Map(message);
        } finally {
            logger.detachAppender(events);
            events.stop();
            logger.setLevel(level);
            config.clearConfigCache("audit");
            if (previous != null) config.putInConfigCache("audit", previous);
        }
    }
}
