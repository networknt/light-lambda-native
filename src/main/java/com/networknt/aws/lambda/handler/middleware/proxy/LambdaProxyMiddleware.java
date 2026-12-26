package com.networknt.aws.lambda.handler.middleware.proxy;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.Handler;
import com.networknt.aws.lambda.handler.LambdaHandler;
import com.networknt.aws.lambda.handler.MiddlewareHandler;
import com.networknt.aws.lambda.handler.middleware.metrics.AbstractMetricsMiddleware;
import com.networknt.config.JsonMapper;
import com.networknt.metrics.MetricsConfig;
import com.networknt.status.Status;
import com.networknt.utility.PathTemplateMatcher;
import com.networknt.utility.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.http.async.SdkAsyncHttpClient;
import software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaAsyncClient;
import software.amazon.awssdk.services.lambda.model.InvokeRequest;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

public class LambdaProxyMiddleware implements MiddlewareHandler {
    private static final Logger LOG = LoggerFactory.getLogger(LambdaProxyMiddleware.class);
    private AbstractMetricsMiddleware metricsMiddleware;

    public static final String FAILED_TO_INVOKE_LAMBDA = "ERR10086";
    public static final String EXCHANGE_HAS_FAILED_STATE = "ERR10087";

    private final LambdaAsyncClient client;
    private final LambdaProxyConfig config;
    private final Map<String, PathTemplateMatcher<String>> methodToMatcherMap = new HashMap<>();

    public LambdaProxyMiddleware() {
        this(LambdaProxyConfig.load(), null);
    }

    LambdaProxyMiddleware(LambdaProxyConfig config, LambdaAsyncClient client) {
        this.config = config;
        this.client = client == null ? initClient(config) : client;
        if (config.isMetricsInjection())
            lookupMetricsMiddleware();
        populateMethodToMatcherMap(config.getFunctions());
        LOG.info("LambdaProxyMiddleware is constructed");
    }

    /**
     * Builds only the route table from the supplied function mapping, without creating an AWS Lambda
     * client. Visible for testing so that the routing behaviour can be exercised without AWS access.
     *
     * @param functions the endpoint to Lambda function mapping, keyed by {@code path@method}
     */
    LambdaProxyMiddleware(final Map<String, String> functions) {
        this.config = null;
        this.client = null;
        populateMethodToMatcherMap(functions);
    }

    private LambdaAsyncClient initClient(LambdaProxyConfig config) {
        /* Create our netty client */
        var readTimeout = config.getReadTimeout();
        var writeTimeout = config.getWriteTimeout();
        var connectionTimeout = config.getConnectionTimeout();
        LOG.debug(
                "Creating 'SdkAsyncHttpClient' with readTimeout = '{}ms' writeTimeout = '{}ms' connectionTimeout = '{}ms'",
                readTimeout,
                writeTimeout,
                connectionTimeout);
        SdkAsyncHttpClient asyncHttpClient = NettyNioAsyncHttpClient.builder()
                .readTimeout(Duration.ofMillis(readTimeout))
                .writeTimeout(Duration.ofMillis(writeTimeout))
                .connectionTimeout(Duration.ofMillis(connectionTimeout))
                .build();

        /* Add some override properties */
        var apiCallTimeout = config.getApiCallTimeout();
        var apiCallAttemptTimeout = config.getApiCallAttemptTimeout();
        LOG.debug("Creating 'ClientOverrideConfiguration' with apiCallTimeout = '{}ms' apiCallAttemptTimeout = '{}ms'",
                apiCallTimeout,
                apiCallAttemptTimeout);
        ClientOverrideConfiguration overrideConfig = ClientOverrideConfiguration.builder()
                .apiCallTimeout(Duration.ofMillis(apiCallTimeout))
                .apiCallAttemptTimeout(Duration.ofMillis(apiCallAttemptTimeout))
                .build();

        /* Build lambda client using the netty client and additional configuration */
        var builder = LambdaAsyncClient.builder().region(Region.of(config.getRegion()))
                .httpClient(asyncHttpClient)
                .overrideConfiguration(overrideConfig);
        if (!StringUtils.isEmpty(config.getEndpointOverride()))
            builder.endpointOverride(URI.create(config.getEndpointOverride()));
        return builder.build();
    }

    @Override
    public Status execute(LightLambdaExchange exchange) {
        LOG.trace("LambdaProxyMiddleware.execute starts.");

        if (!exchange.hasFailedState()) {
            /* invoke lambda function */
            var path = exchange.getRequest().getPath();
            var method = normalizeMethod(exchange.getRequest().getHttpMethod());
            LOG.debug("Request path: {} -- Request method: {} -- Start time: {}", path, method, System.currentTimeMillis());
            var functionName = resolveFunctionName(path, method);
            if (functionName == null) {
                LOG.error("No lambda function found for path: {} and method: {}", path, method);
                return new Status(FAILED_TO_INVOKE_LAMBDA, path + "@" + method);
            }
            LOG.trace("Function name: {}", functionName);
            var res = this.invokeFunction(this.client, functionName, exchange);
            if (res == null) {
                return backendFailure(functionName);
            }
            if (res.functionError() != null) {
                var metadata = res.responseMetadata();
                LOG.error("Lambda function {} failed: functionError={}, requestId={}", functionName,
                        res.functionError(), metadata == null ? null : metadata.requestId());
                return backendFailure(functionName);
            }
            var responseEvent = parseResponse(functionName, res);
            if (responseEvent == null) {
                return backendFailure(functionName);
            }
            LOG.trace("Response status: {} -- Body length: {}", responseEvent.getStatusCode(),
                    responseEvent.getBody() == null ? 0 : responseEvent.getBody().length());
            if (responseEvent.getIsBase64Encoded() == null && responseEvent.getBody() != null) {
                LOG.trace("Response event does not have base64encoding set, setting false as default...");
                responseEvent.setIsBase64Encoded(false);
            }
            exchange.setInitialResponse(responseEvent);
            LOG.trace("LambdaProxyMiddleware.execute ends.");
            return this.successMiddlewareStatus();
        } else {
            LOG.error("Exchange has failed state {}", exchange.getState());
            return new Status(EXCHANGE_HAS_FAILED_STATE, exchange.getState());
        }
    }

    /**
     * Resolves the Lambda function configured for the given request path and HTTP method.
     * <p>
     * Returns {@code null} both when no matcher is registered for the method and when the method has a
     * matcher but no template matches the path, so that the caller can treat every routing miss the
     * same way.
     *
     * @param path   the request path
     * @param method the request HTTP method, already normalized to lower case
     * @return the configured Lambda function name, or {@code null} when the request does not route
     */
    String resolveFunctionName(final String path, final String method) {
        PathTemplateMatcher<String> matcher = this.methodToMatcherMap.get(method);
        if (matcher == null)
            return null;
        PathTemplateMatcher.PathMatchResult<String> result = matcher.match(path);
        return result == null ? null : result.getValue();
    }

    private void populateMethodToMatcherMap(final Map<String, String> functions) {
        this.methodToMatcherMap.clear();
        for (var entry : functions.entrySet()) {
            var endpoint = entry.getKey();
            var separatorIndex = endpoint.lastIndexOf('@');
            if (separatorIndex < 1 || separatorIndex == endpoint.length() - 1) {
                LOG.error("Skipping lambda-proxy function '{}': the key must use the 'path@method' format.", endpoint);
                continue;
            }
            var path = endpoint.substring(0, separatorIndex);
            var method = normalizeMethod(endpoint.substring(separatorIndex + 1));
            PathTemplateMatcher<String> matcher = this.methodToMatcherMap.computeIfAbsent(method,
                    k -> new PathTemplateMatcher<>());
            // Slashless duplicates historically reached add() and failed startup.
            if (path.startsWith("/") && matcher.get(path) != null) {
                LOG.warn("Duplicate lambda-proxy path {} {}: keeping the first registered function.", method, path);
                continue;
            }
            matcher.add(path, entry.getValue());
        }
    }

    /**
     * Normalizes an HTTP method to lower case so that the route table built from the configuration
     * and the lookup performed for an incoming request always agree on the key.
     *
     * @param method the HTTP method to normalize
     * @return the method in lower case
     */
    private static String normalizeMethod(final String method) {
        return method.toLowerCase(Locale.ROOT);
    }

    private InvokeResponse invokeFunction(
            final LambdaAsyncClient client,
            final String functionName,
            final LightLambdaExchange exchange
    ) {
        String serializedEvent = JsonMapper.toJson(exchange.getFinalizedRequest(false));
        try {
            var payload = SdkBytes.fromUtf8String(serializedEvent);
            var request = InvokeRequest.builder()
                    .functionName(functionName)
                    .logType(config.getLogType())
                    .payload(payload)
                    .build();
            long startTime = System.nanoTime();
            CompletableFuture<InvokeResponse> futureResponse = client.invoke(request)
                    .thenApply(res -> {
                        this.optionalMetricsInject(startTime, exchange);
                        return res;
                    });
            return futureResponse.get();
        } catch (ExecutionException | CompletionException | SdkException e) {
            logInvocationFailure(functionName, e);
        } catch (InterruptedException e) {
            LOG.error("Lambda invocation interrupted for {}", functionName);
            Thread.currentThread().interrupt();
        }
        return null;
    }

    private static Status backendFailure(String functionName) {
        Status status = new Status(FAILED_TO_INVOKE_LAMBDA, functionName);
        status.setStatusCode(502);
        return status;
    }

    private static APIGatewayProxyResponseEvent parseResponse(String functionName, InvokeResponse response) {
        try {
            var event = JsonMapper.fromJson(response.payload().asUtf8String(), APIGatewayProxyResponseEvent.class);
            if (event != null && event.getStatusCode() != null) {
                return event;
            }
            LOG.error("Invalid Lambda response from {}: missing response or statusCode", functionName);
        } catch (RuntimeException e) {
            // Deserialization errors can quote the response body.
            LOG.error("Invalid Lambda response from {}: {}", functionName, causeTypes(e));
        }
        return null;
    }

    private static void logInvocationFailure(String functionName, Throwable failure) {
        while ((failure instanceof ExecutionException || failure instanceof CompletionException)
                && failure.getCause() != null) {
            failure = failure.getCause();
        }
        String type = failure.getClass().getSimpleName();
        if (failure instanceof AwsServiceException aws) {
            var details = aws.awsErrorDetails();
            LOG.error("Lambda invocation failed for {}: {}, AWS error code={}, HTTP status={}",
                    functionName, type, details == null ? null : details.errorCode(), aws.statusCode());
        } else if (failure instanceof SdkClientException) {
            LOG.error("Lambda invocation failed for {}: {}", functionName, causeTypes(failure));
        } else {
            LOG.error("Lambda invocation failed for {}: {}", functionName, type);
        }
    }

    private static String causeTypes(Throwable failure) {
        var types = new StringJoiner(" > ");
        // Bound traversal even for cyclic exception chains.
        for (int depth = 0; failure != null && depth < 8; depth++) {
            types.add(failure.getClass().getSimpleName());
            failure = failure.getCause();
        }
        return types.toString();
    }

    @Override
    public boolean isEnabled() {
        return config.isEnabled();
    }

    private void optionalMetricsInject(final long startTime, final LightLambdaExchange exchange) {
        if (config.isMetricsInjection()) {
            if (metricsMiddleware == null)
                lookupMetricsMiddleware();

            if (metricsMiddleware != null) {
                LOG.trace("Inject metrics for {}", config.getMetricsName());
                metricsMiddleware.injectMetrics(exchange, startTime, config.getMetricsName(), null);
            }
        }
    }

    private void lookupMetricsMiddleware() {
        // get the metrics middleware instance from the chain.
        Map<String, LambdaHandler> handlers = Handler.getHandlers();
        this.metricsMiddleware = (AbstractMetricsMiddleware) handlers.get(MetricsConfig.CONFIG_NAME);
        if (metricsMiddleware == null) {
            LOG.error("An instance of MetricsMiddleware is not configured in the handler.yml file.");
        }
    }

}
