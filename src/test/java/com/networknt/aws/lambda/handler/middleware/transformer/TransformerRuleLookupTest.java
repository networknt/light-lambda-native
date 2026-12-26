package com.networknt.aws.lambda.handler.middleware.transformer;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.networknt.aws.lambda.handler.middleware.transformer.AbstractTransformerMiddleware.findRules;
import static org.junit.jupiter.api.Assertions.assertEquals;

class TransformerRuleLookupTest {
    @Test
    void firstMatchingPrefixWinsInConfiguredOrder() {
        var endpoints = new LinkedHashMap<String, Object>();
        endpoints.put("/v1@POST", Map.of("req-tra", List.of("broad")));
        endpoints.put("/v1/pets@post", Map.of("req-tra", List.of("specific")));

        assertEquals(List.of("broad"), findRules(endpoints, "post", "/v1/pets", "req-tra"));
        assertEquals(List.of("specific"), findRules(endpoints.reversed(), "post", "/v1/pets", "req-tra"));
    }

    @Test
    void missingMethodIsReportedOncePerRuleSetAcrossBothPhases() {
        var endpoints = new LinkedHashMap<String, Object>();
        endpoints.put("/v2/pets", Map.of("req-tra", List.of("invalid")));
        endpoints.put("/v2/pets@POST", Map.of("req-tra", List.of("validate")));
        endpoints.put("/v2/other@", Map.of());
        Logger logger = (Logger) LoggerFactory.getLogger(AbstractTransformerMiddleware.class);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            assertEquals(List.of("validate"), findRules(endpoints, "post", "/v2/pets", "req-tra"));
            assertEquals(List.of(), findRules(endpoints, "post", "/v2/pets", "res-tra"));
            assertEquals(2, events.list.size());
            findRules(new LinkedHashMap<>(endpoints), "post", "/v2/pets", "req-tra");
            assertEquals(4, events.list.size());
            for (var event : events.list) {
                assertEquals(Level.ERROR, event.getLevel());
            }
            assertEquals(List.of("/v2/pets", "/v2/other@", "/v2/pets", "/v2/other@"),
                    events.list.stream().map(event -> event.getArgumentArray()[0]).toList());
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }
}
