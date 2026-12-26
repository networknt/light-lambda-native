package com.networknt.aws.lambda.handler.middleware.limit;


import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.handler.MiddlewareHandler;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.networknt.aws.lambda.utility.HeaderValue;
import com.networknt.exception.FrameworkException;
import com.networknt.limit.LimitConfig;
import com.networknt.limit.RateLimitResponse;
import com.networknt.status.Status;
import com.networknt.utility.Constants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;

public class LimitMiddleware implements MiddlewareHandler {
    private static final Logger LOG = LoggerFactory.getLogger(LimitMiddleware.class);
    public static final String RATE_LIMIT_EXCEEDED = "ERR10088";
    private final LimitConfig config;
    private final RateLimiter rateLimiter;

    public LimitMiddleware() {
        this(LimitConfig.CONFIG_NAME);
    }

    public LimitMiddleware(String configName) {
        config = LimitConfig.load(configName);
        try {
            rateLimiter = config.isEnabled() ? new RateLimiter(config) : null;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot initialize rate limiter for " + configName, e);
        }
    }

    @Override
    public Status execute(final LightLambdaExchange exchange) {
        LOG.debug("LimitMiddleware.execute starts.");

        if (rateLimiter == null) {
            return disabledMiddlewareStatus();
        }
        RateLimitResponse rateLimitResponse;
        try {
            rateLimitResponse = rateLimiter.handleRequest(exchange, config.getKey());
        } catch (FrameworkException e) {
            if (e.getStatus() == null) {
                throw e;
            }
            return e.getStatus();
        }
        if (rateLimitResponse.isAllow()) {
            LOG.debug("LimitHandler.handleRequest ends.");
            return successMiddlewareStatus();
        } else {
            Status status = new Status(RATE_LIMIT_EXCEEDED);
            var responseEvent = new APIGatewayProxyResponseEvent();
            var headers = new HashMap<String, String>();
            headers.put(HeaderKey.CONTENT_TYPE, HeaderValue.APPLICATION_JSON);
            headers.put(Constants.RATELIMIT_LIMIT, rateLimitResponse.getHeaders().get(Constants.RATELIMIT_LIMIT));
            headers.put(Constants.RATELIMIT_REMAINING, rateLimitResponse.getHeaders().get(Constants.RATELIMIT_REMAINING));
            headers.put(Constants.RATELIMIT_RESET, rateLimitResponse.getHeaders().get(Constants.RATELIMIT_RESET));
            responseEvent.setHeaders(headers);
            int statusCode = config.getErrorCode()==0 ? 429:config.getErrorCode();
            responseEvent.setStatusCode(statusCode);
            responseEvent.setIsBase64Encoded(false);
            responseEvent.setBody(status.toString());
            exchange.setInitialResponse(responseEvent);
            LOG.warn("LimitHandler.handleRequest ends with an error code {}", RATE_LIMIT_EXCEEDED);
            return status;
        }
    }

    @Override
    public boolean isEnabled() {
        return rateLimiter != null && config.isEnabled();
    }
}
