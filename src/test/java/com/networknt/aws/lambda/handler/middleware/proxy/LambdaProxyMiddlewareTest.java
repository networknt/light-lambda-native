package com.networknt.aws.lambda.handler.middleware.proxy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.amazonaws.services.lambda.runtime.Context;
import com.networknt.aws.lambda.InvocationResponse;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.TestUtils;
import com.networknt.aws.lambda.handler.chain.Chain;
import com.networknt.aws.lambda.handler.chain.ChainExecutor;
import com.networknt.status.Status;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.awscore.AwsResponseMetadata;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.lambda.LambdaAsyncClient;
import software.amazon.awssdk.services.lambda.model.InvokeRequest;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;
import software.amazon.awssdk.services.lambda.model.LambdaException;

import java.net.ConnectException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Routing tests for {@link LambdaProxyMiddleware}.
 * <p>
 * These exercise the real middleware rather than {@code MockLambdaProxyMiddleware}, which resolves
 * functions through a plain map lookup and therefore cannot cover the matcher logic at all.
 */
public class LambdaProxyMiddlewareTest {

    private static final Map<String, String> FUNCTIONS = Map.of(
            "/v1/pets@get", "PetsGetFunction",
            "/v1/pets@post", "PetsPostFunction",
            "/v1/pets/{petId}@get", "PetsPetIdGetFunction");

    private static LightLambdaExchange exchangeFor(final String path, final String method) {
        var requestEvent = TestUtils.createTestRequestEvent();
        requestEvent.setPath(path);
        requestEvent.setHttpMethod(method);

        InvocationResponse invocation = InvocationResponse.builder()
                .requestId("12345")
                .event(requestEvent)
                .build();

        Context lambdaContext = new LambdaContext(invocation.getRequestId());
        final var exchange = new LightLambdaExchange(lambdaContext, null);
        exchange.setInitialRequest(requestEvent);
        return exchange;
    }

    @Test
    void logsAwsCodeAndStatusWithoutRequestData() {
        var error = LambdaException.builder()
                .statusCode(403)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("AccessDeniedException")
                        .errorMessage("private-credential").build())
                .message("private-credential")
                .build();
        assertSafeFailure(CompletableFuture.failedFuture(error), "LambdaException", "AccessDeniedException", "403");
    }

    @Test
    void logsTimeoutInsteadOfCompletionWrapper() {
        var timeout = ApiCallTimeoutException.create(1000);
        assertSafeFailure(CompletableFuture.failedFuture(new CompletionException(timeout)), "ApiCallTimeoutException");
    }

    @Test
    void logsSdkClientCauseTypesWithoutMessages() {
        var error = SdkClientException.create("private-credential", new ConnectException("private-credential"));
        assertSafeFailure(CompletableFuture.failedFuture(error), "SdkClientException > ConnectException");
    }

    @Test
    void reportsFunctionErrorBeforeParsingThePayload() {
        var response = InvokeResponse.builder().statusCode(200).functionError("Unhandled")
                .payload(SdkBytes.fromUtf8String("{\"errorMessage\":\"private-credential\"}")).build();
        assertSafeFailure(CompletableFuture.completedFuture(response), "Unhandled");
        var metadata = new AwsResponseMetadata(Map.of("AWS_REQUEST_ID", "fixture-request-id")) {};
        var builder = response.toBuilder();
        builder.responseMetadata(metadata);
        var withId = builder.build();
        assertSafeFailure(CompletableFuture.completedFuture(withId), "Unhandled", "fixture-request-id");
    }

    @Test
    void rejectsMalformedAndIncompleteResponsesWithoutLoggingThePayload() {
        for (String body : new String[]{"\"private-credential\"", "{\"body\":\"private-credential\"}", "null"}) {
            var response = InvokeResponse.builder().statusCode(200).payload(SdkBytes.fromUtf8String(body)).build();
            assertSafeFailure(CompletableFuture.completedFuture(response), "Invalid Lambda response");
        }
    }

    @Test
    void reportsParseCauseWithoutResponseText() {
        var response = InvokeResponse.builder().statusCode(200)
                .payload(SdkBytes.fromUtf8String("{\"body\":\"private-credential\",")).build();
        assertSafeFailure(CompletableFuture.completedFuture(response), "Invalid Lambda response", "RuntimeException >");
    }

    @Test
    void passesThroughValidBackendResponse() {
        var response = InvokeResponse.builder().statusCode(200)
                .payload(SdkBytes.fromUtf8String("{\"statusCode\":201,\"body\":\"created\"}")).build();
        var exchange = invoke(CompletableFuture.completedFuture(response));
        var result = exchange.getFinalizedResponse(false);
        Assertions.assertEquals(201, result.getStatusCode());
        Assertions.assertEquals("created", result.getBody());
        Assertions.assertEquals(Boolean.FALSE, result.getIsBase64Encoded());
    }

    private static LightLambdaExchange invoke(CompletableFuture<InvokeResponse> invocation) {
        var client = new LambdaAsyncClient() {
            @Override
            public CompletableFuture<InvokeResponse> invoke(InvokeRequest request) {
                Assertions.assertTrue(request.payload().asUtf8String().contains("private-credential"));
                return invocation;
            }

            @Override
            public String serviceName() { return "lambda"; }

            @Override
            public void close() { }
        };
        var config = LambdaProxyConfig.load();
        var middleware = new LambdaProxyMiddleware(config, client);
        var chain = new Chain();
        chain.addChainable(middleware);
        chain.setFinalized(true);
        var exchange = new LightLambdaExchange(new LambdaContext("privacy"), chain);
        exchange.setInitialRequest(TestUtils.createTestRequestEvent().withPath("/v1/pets").withHttpMethod("GET"));
        exchange.getRequest().getHeaders().put("Authorization", "Bearer private-credential");
        exchange.executeChain();
        return exchange;
    }

    private static void assertSafeFailure(CompletableFuture<InvokeResponse> invocation, String... expected) {
        var logger = (Logger) LoggerFactory.getLogger(LambdaProxyMiddleware.class);
        var chainLogger = (Logger) LoggerFactory.getLogger(ChainExecutor.class);
        var previous = logger.getLevel();
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        chainLogger.addAppender(events);
        logger.setLevel(Level.TRACE);
        try {
            var response = invoke(invocation).getFinalizedResponse(false);
            Assertions.assertEquals(502, response.getStatusCode());
            Assertions.assertTrue(response.getBody().contains(LambdaProxyMiddleware.FAILED_TO_INVOKE_LAMBDA));
            Assertions.assertFalse(response.getBody().contains("private-credential"));
            Assertions.assertFalse(response.getBody().contains("ERR14004"));
            for (var event : events.list) {
                Assertions.assertFalse(event.getFormattedMessage().contains("private-credential"));
                Assertions.assertNull(event.getThrowableProxy());
            }
            var errors = events.list.stream().filter(event -> event.getLevel() == Level.ERROR)
                    .map(ILoggingEvent::getFormattedMessage).toList();
            Assertions.assertTrue(errors.stream().anyMatch(message -> message.contains("PetsGetFunction")
                    && java.util.Arrays.stream(expected).allMatch(message::contains)), errors::toString);
            Assertions.assertFalse(errors.stream().anyMatch(message -> message.contains("CompletionException")));
        } finally {
            logger.detachAppender(events);
            chainLogger.detachAppender(events);
            logger.setLevel(previous);
            events.stop();
        }
    }

    @Test
    public void testResolveFunctionNameMatchesConfiguredRoute() {
        var middleware = new LambdaProxyMiddleware(FUNCTIONS);
        Assertions.assertEquals("PetsGetFunction", middleware.resolveFunctionName("/v1/pets", "get"));
        Assertions.assertEquals("PetsPostFunction", middleware.resolveFunctionName("/v1/pets", "post"));
    }

    @Test
    public void testResolveFunctionNameMatchesPathTemplate() {
        var middleware = new LambdaProxyMiddleware(FUNCTIONS);
        Assertions.assertEquals("PetsPetIdGetFunction", middleware.resolveFunctionName("/v1/pets/123", "get"));
    }

    /**
     * Regression test for the NPE reported in issue #173. The path matches a configured function but
     * no matcher is registered for the method, which used to dereference a null matcher.
     */
    @Test
    public void testResolveFunctionNameReturnsNullWhenMethodHasNoMatcher() {
        var middleware = new LambdaProxyMiddleware(FUNCTIONS);
        Assertions.assertNull(middleware.resolveFunctionName("/v1/pets", "delete"));
    }

    @Test
    public void testResolveFunctionNameReturnsNullWhenPathDoesNotMatch() {
        var middleware = new LambdaProxyMiddleware(FUNCTIONS);
        Assertions.assertNull(middleware.resolveFunctionName("/v1/unknown", "get"));
    }

    /**
     * Regression test for issue #173 at the middleware boundary. An unmapped method must produce a
     * routing failure status rather than throwing.
     */
    @Test
    public void testExecuteReturnsFailureStatusWhenMethodHasNoMatcher() {
        var middleware = new LambdaProxyMiddleware(FUNCTIONS);
        Status status = Assertions.assertDoesNotThrow(
                () -> middleware.execute(exchangeFor("/v1/pets", "DELETE")));
        Assertions.assertEquals(400, status.getStatusCode());
        Assertions.assertEquals(LambdaProxyMiddleware.FAILED_TO_INVOKE_LAMBDA, status.getCode());
        Assertions.assertTrue(status.getDescription().contains("/v1/pets@delete"),
                "expected the failure description to identify the unroutable endpoint, but was: "
                        + status.getDescription());
    }

    @Test
    public void testExecuteReturnsFailureStatusWhenPathDoesNotMatch() {
        var middleware = new LambdaProxyMiddleware(FUNCTIONS);
        Status status = Assertions.assertDoesNotThrow(
                () -> middleware.execute(exchangeFor("/v1/unknown", "GET")));
        Assertions.assertEquals(400, status.getStatusCode());
        Assertions.assertEquals(LambdaProxyMiddleware.FAILED_TO_INVOKE_LAMBDA, status.getCode());
    }

    /**
     * The route table is keyed by the configured method and looked up with the request method, so both
     * sides must agree on case. An upper case configuration key used to register a route that no
     * request could ever reach.
     */
    @Test
    public void testUpperCaseConfiguredMethodStillRoutes() {
        var middleware = new LambdaProxyMiddleware(Map.of("/v1/pets@GET", "PetsGetFunction"));
        Assertions.assertEquals("PetsGetFunction", middleware.resolveFunctionName("/v1/pets", "get"));
    }

    @Test
    public void testMixedCaseConfiguredMethodStillRoutes() {
        var middleware = new LambdaProxyMiddleware(Map.of("/v1/pets@Delete", "PetsDeleteFunction"));
        Assertions.assertEquals("PetsDeleteFunction", middleware.resolveFunctionName("/v1/pets", "delete"));
    }

    /**
     * The request method is upper case on the wire, so an upper case configuration key must be
     * reachable through the same normalization {@code execute} applies before the lookup.
     */
    @Test
    public void testUpperCaseConfiguredMethodIsReachableByAnUpperCaseRequest() {
        var middleware = new LambdaProxyMiddleware(Map.of("/v1/pets@POST", "PetsPostFunction"));
        var exchange = exchangeFor("/v1/pets", "POST");
        var method = exchange.getRequest().getHttpMethod().toLowerCase(java.util.Locale.ROOT);
        Assertions.assertEquals("PetsPostFunction",
                middleware.resolveFunctionName(exchange.getRequest().getPath(), method));
    }

    /**
     * A path containing '@' must still split on the separator before the method rather than the first
     * '@' in the key.
     */
    @Test
    public void testPathContainingSeparatorIsSplitOnTheLastSeparator() {
        var middleware = new LambdaProxyMiddleware(Map.of("/v1/users/{user@domain}@get", "UserGetFunction"));
        Assertions.assertEquals("UserGetFunction", middleware.resolveFunctionName("/v1/users/a@b.com", "get"));
    }

    @Test
    public void testMalformedConfigurationKeysAreSkippedWithoutFailingStartup() {
        var functions = new HashMap<String, String>();
        functions.put("/v1/pets", "MissingMethodFunction");
        functions.put("@get", "MissingPathFunction");
        functions.put("/v1/pets@", "EmptyMethodFunction");
        functions.put("/v1/pets@get", "PetsGetFunction");

        var middleware = Assertions.assertDoesNotThrow(() -> new LambdaProxyMiddleware(functions));
        Assertions.assertEquals("PetsGetFunction", middleware.resolveFunctionName("/v1/pets", "get"),
                "a malformed entry must not prevent the valid entries from being registered");
    }
}
