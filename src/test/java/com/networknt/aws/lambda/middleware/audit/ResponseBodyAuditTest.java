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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ResponseBodyAuditTest {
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
}
