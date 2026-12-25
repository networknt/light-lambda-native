package com.networknt.aws.lambda.handler;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.networknt.aws.lambda.handler.chain.Chain;
import com.networknt.handler.config.EndpointSource;
import com.networknt.handler.config.HandlerConfig;
import com.networknt.handler.config.PathChain;
import com.networknt.utility.PathTemplateMatcher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class DuplicatePathChainTest {
    private final Map<String, Chain> chains = new HashMap<>(Handler.handlerListById);
    private final Map<String, PathTemplateMatcher<String>> matchers = new HashMap<>(Handler.methodToMatcherMap);
    private final Logger logger = (Logger) LoggerFactory.getLogger(Handler.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final HandlerConfig config = HandlerConfig.load("handler-duplicate-paths");

    @BeforeEach
    void isolateRoutes() {
        Handler.handlerListById.clear();
        Handler.methodToMatcherMap.clear();
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void restoreRoutes() {
        logger.detachAppender(logs);
        logs.stop();
        Handler.handlerListById.clear();
        Handler.handlerListById.putAll(chains);
        Handler.methodToMatcherMap.clear();
        Handler.methodToMatcherMap.putAll(matchers);
    }

    @ParameterizedTest
    @CsvSource({
            "/users/{id}, /users/{id}, false",
            "users/{id}, /users/{id}, false",
            "/users/{id}, users/{id}, true",
            "users/{id}, users/{id}, true"
    })
    void duplicatePaths(String first, String second, boolean rejects) {
        config.getPaths().getFirst().setPath(first);
        Handler.initPaths(config);
        var matcher = Handler.methodToMatcherMap.get("get");
        var id = matcher.match("/users/42").getValue();
        var chain = Handler.handlerListById.get(id);
        assertNotNull(chain);

        config.getPaths().getFirst().setPath(second);
        if (rejects) {
            var error = assertThrows(RuntimeException.class, () -> Handler.initPaths(config));
            assertTrue(error.getMessage().contains("Cannot add path template"));
        } else {
            Handler.initPaths(config);
            assertTrue(logs.list.stream().anyMatch(event -> event.getLevel() == Level.WARN
                    && event.getFormattedMessage().contains("get /users/{id}")));
        }
        assertEquals(id, Handler.methodToMatcherMap.get("get").match("/users/42").getValue());
        assertEquals(Map.of(id, chain), Handler.handlerListById);
    }

    @Test
    void sourcedDuplicateWithoutSlashStillFailsStartup() {
        var source = new PathChain();
        source.setSource(DuplicateSource.class.getName());
        source.setExec(List.of());
        config.setPaths(List.of(config.getPaths().getFirst(), source));
        var error = assertThrows(RuntimeException.class, () -> Handler.initPaths(config));
        assertTrue(error.getMessage().contains("Cannot add path template"));
        assertEquals(1, Handler.handlerListById.size());
    }

    public static class DuplicateSource implements EndpointSource {
        @Override
        public Iterable<Endpoint> listEndpoints() {
            return List.of(new Endpoint("users/{id}", "get"));
        }
    }
}
