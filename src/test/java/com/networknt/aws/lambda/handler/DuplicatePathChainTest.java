package com.networknt.aws.lambda.handler;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.handler.chain.Chain;
import com.networknt.handler.config.EndpointSource;
import com.networknt.handler.config.HandlerConfig;
import com.networknt.handler.config.PathChain;
import com.networknt.utility.PathTemplateMatcher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.api.util.DefaultLocale;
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
    @DefaultLocale("tr-TR")
    @CsvSource({"GET, GET", "GeT, get", "get, gEt", "OPTIONS, options", "OPTIONS, OPTIONS"})
    void selectsConfiguredChainRegardlessOfMethodCase(String configured, String requested) {
        config.getPaths().getFirst().setMethod(configured);
        Handler.initPaths(config);
        var request = new APIGatewayProxyRequestEvent()
                .withPath("/users/42")
                .withHttpMethod(requested)
                .withPathParameters(new HashMap<>())
                .withQueryStringParameters(new HashMap<>());
        var chain = Handler.handlerListById.values().iterator().next();
        assertSame(chain, Handler.getChain(request));
        assertEquals("42", request.getPathParameters().get("id"));
        assertNull(Handler.getChain(request.withHttpMethod("POST")));
    }

    @ParameterizedTest
    @CsvSource({"false, false", "true, false", "false, true", "true, true"})
    void mergesRouteVariablesIntoOptionalRequestMaps(boolean hasQuery, boolean hasPath) {
        config.getPaths().getFirst().setMethod("GET");
        Handler.initPaths(config);
        var request = new APIGatewayProxyRequestEvent().withPath("/users/42").withHttpMethod("GET");
        if (hasQuery) {
            request.setQueryStringParameters(new HashMap<>(Map.of("page", "2", "id", "old")));
        }
        if (hasPath) {
            request.setPathParameters(new HashMap<>(Map.of("tenant", "acme")));
        }

        assertSame(Handler.handlerListById.values().iterator().next(), Handler.getChain(request));
        assertEquals(hasQuery ? Map.of("page", "2", "id", "42") : Map.of("id", "42"),
                request.getQueryStringParameters());
        assertEquals(hasPath ? Map.of("tenant", "acme", "id", "42") : Map.of("id", "42"),
                request.getPathParameters());
        assertNotSame(request.getQueryStringParameters(), request.getPathParameters());
    }

    @Test
    void staticRouteLeavesMissingParameterMapsUnset() {
        config.getPaths().getFirst().setPath("/users");
        Handler.initPaths(config);
        var request = new APIGatewayProxyRequestEvent().withPath("/users").withHttpMethod("GET");
        assertNotNull(Handler.getChain(request));
        assertNull(request.getQueryStringParameters());
        assertNull(request.getPathParameters());
    }

    @ParameterizedTest
    @CsvSource({
            "/users/{id}, get, /users/{id}, get, false",
            "users/{id}, get, /users/{id}, get, false",
            "/users/{id}, get, users/{id}, get, true",
            "users/{id}, get, users/{id}, get, true",
            "/users/{id}, GET, /users/{id}, get, false",
            "/users/{id}, get, users/{id}, GET, true"
    })
    void duplicatePaths(String first, String firstMethod, String second, String secondMethod, boolean rejects) {
        config.getPaths().getFirst().setPath(first);
        config.getPaths().getFirst().setMethod(firstMethod);
        Handler.initPaths(config);
        var matcher = Handler.methodToMatcherMap.get("get");
        assertNotNull(matcher);
        var id = matcher.match("/users/42").getValue();
        var chain = Handler.handlerListById.get(id);
        assertNotNull(chain);

        config.getPaths().getFirst().setPath(second);
        config.getPaths().getFirst().setMethod(secondMethod);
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
