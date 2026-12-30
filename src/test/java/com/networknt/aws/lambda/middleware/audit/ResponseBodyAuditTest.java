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
import com.networknt.aws.lambda.handler.middleware.router.LambdaRouterMiddleware;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.networknt.config.Config;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.HashMap;
import com.networknt.config.JsonMapper;
import com.networknt.utility.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ResponseBodyAuditTest {
    @ParameterizedTest
    @ValueSource(strings = {"application/json", "text/plain", "absent", "empty"})
    void maskedAuditOmitsBase64Requests(String type) {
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
            config.putInConfigCache("audit", Map.of("enabled", true, "mask", true, "statusCode", true,
                    "headers", List.of(), "audit", List.of("requestBody"), "requestBodyMaxSize", 100));
            var chain = new Chain();
            chain.addChainable(new AuditMiddleware());
            chain.setFinalized(true);
            var exchange = new LightLambdaExchange(new LambdaContext("audit"), chain);
            String body = switch (type) {
                case "absent" -> null;
                case "empty" -> "";
                default -> "e30=";
            };
            var request = new APIGatewayProxyRequestEvent().withPath("/test").withHttpMethod("POST")
                    .withHeaders(Map.of("Content-Type", type)).withIsBase64Encoded(true).withBody(body);
            exchange.setInitialRequest(request);
            var response = new APIGatewayProxyResponseEvent().withStatusCode(200).withBody("ok");
            exchange.setDirectResponse(response);
            exchange.executeChain();
            assertSame(response, exchange.getFinalizedResponse(false));
            assertEquals(body, request.getBody());
            assertTrue(request.getIsBase64Encoded());
            assertEquals(1, events.list.size());
            var log = events.list.get(0).getFormattedMessage();
            if (body == null || body.isEmpty()) {
                assertFalse(JsonMapper.string2Map(log).containsKey("requestBody"));
            } else {
                assertFalse(log.contains(body));
                assertEquals("[base64 body omitted]", JsonMapper.string2Map(log).get("requestBody"));
            }
        } finally {
            logger.detachAppender(events);
            events.stop();
            logger.setLevel(level);
            config.clearConfigCache("audit");
            if (previous != null) config.putInConfigCache("audit", previous);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json", "text/plain"})
    void maskedAuditOmitsBase64FromRouter(String type) throws Exception {
        var config = Config.getInstance();
        var previous = config.getJsonMapConfig("audit");
        Logger logger = (Logger) LoggerFactory.getLogger(Constants.AUDIT_LOGGER);
        var level = logger.getLevel();
        var events = new ListAppender<ILoggingEvent>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", http -> {
            try (http) {
                http.getResponseHeaders().set("Content-Type", type);
                http.getResponseHeaders().set("Content-Encoding", "gzip");
                http.sendResponseHeaders(200, 3);
                http.getResponseBody().write(new byte[]{1, 2, 3});
            }
        });
        server.start();
        events.start();
        logger.addAppender(events);
        try {
            logger.setLevel(Level.INFO);
            config.clearConfigCache("audit");
            config.putInConfigCache("audit", Map.of("enabled", true, "mask", true, "statusCode", true,
                    "headers", List.of(), "audit", List.of("responseBody"), "responseBodyMaxSize", 100));
            var chain = new Chain();
            chain.addChainable(new AuditMiddleware());
            chain.addChainable(new LambdaRouterMiddleware() {
                @Override
                protected String resolveHost(String id) {
                    return "http://127.0.0.1:" + server.getAddress().getPort();
                }
            });
            chain.setFinalized(true);
            var exchange = new LightLambdaExchange(new LambdaContext("audit"), chain);
            exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withPath("/test").withHttpMethod("GET")
                    .withHeaders(new HashMap<>(Map.of(HeaderKey.SERVICE_ID, "fixture"))));
            exchange.executeChain();
            var response = exchange.getFinalizedResponse(false);
            assertTrue(response.getIsBase64Encoded());
            assertEquals("AQID", response.getBody());
            assertEquals(1, events.list.size());
            var log = events.list.get(0).getFormattedMessage();
            assertFalse(log.contains(response.getBody()));
            assertEquals("[base64 body omitted]", JsonMapper.string2Map(log).get("responseBody"));
        } finally {
            server.stop(0);
            logger.detachAppender(events);
            events.stop();
            logger.setLevel(level);
            config.clearConfigCache("audit");
            if (previous != null) config.putInConfigCache("audit", previous);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void completionLogsBodyWithoutConsumingResponse(boolean headers) {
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
            config.putInConfigCache("audit", Map.of("enabled", true, "statusCode", true,
                    "headers", List.of(), "audit", List.of("responseBody"), "responseBodyMaxSize", 6));
            var chain = new Chain();
            chain.addChainable(new AuditMiddleware());
            chain.setFinalized(true);
            var exchange = new LightLambdaExchange(new LambdaContext("audit"), chain);
            exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withPath("/test").withHttpMethod("GET"));
            var response = new APIGatewayProxyResponseEvent().withStatusCode(403).withBody("denied!");
            if (headers) response.setHeaders(Map.of("Content-Type", "text/plain"));
            exchange.setDirectResponse(response);
            exchange.executeChain();
            assertSame(response, exchange.getFinalizedResponse(false));
            assertEquals("denied!", response.getBody());
            assertEquals(1, events.list.size());
            assertEquals("denied", JsonMapper.string2Map(events.list.get(0).getFormattedMessage()).get("responseBody"));
        } finally {
            logger.detachAppender(events);
            events.stop();
            logger.setLevel(level);
            config.clearConfigCache("audit");
            if (previous != null) config.putInConfigCache("audit", previous);
        }
    }

    @Test
    void auditFailurePreservesResponseAndRunsRemainingListeners() {
        var config = Config.getInstance();
        var previous = config.getJsonMapConfig("audit");
        try {
            config.clearConfigCache("audit");
            config.putInConfigCache("audit", Map.of("enabled", true, "statusCode", true,
                    "headers", List.of(), "audit", List.of("responseBody"), "responseBodyMaxSize", 100));
            var chain = new Chain();
            chain.addChainable(new AuditMiddleware());
            chain.setFinalized(true);
            var exchange = new LightLambdaExchange(new LambdaContext("audit"), chain);
            exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withPath("/test").withHttpMethod("GET"));
            var calls = new ArrayList<String>();
            var response = new APIGatewayProxyResponseEvent() {
                @Override
                public Map<String, String> getHeaders() {
                    calls.add("audit");
                    throw new IllegalStateException("Cannot read headers");
                }
            }.withStatusCode(200).withBody("ok");
            exchange.setDirectResponse(response);
            // Completion runs in reverse registration order.
            exchange.addResponseCompleteListener(e -> calls.add("first"));
            exchange.addResponseCompleteListener(e -> calls.add("second"));
            exchange.executeChain();

            assertSame(response, exchange.getFinalizedResponse(false));
            assertEquals(List.of("audit", "second", "first"), calls);
            assertEquals("ok", response.getBody());
            assertEquals(200, response.getStatusCode());
        } finally {
            config.clearConfigCache("audit");
            if (previous != null) config.putInConfigCache("audit", previous);
        }
    }
}
