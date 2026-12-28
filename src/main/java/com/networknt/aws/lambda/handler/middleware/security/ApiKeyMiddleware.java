package com.networknt.aws.lambda.handler.middleware.security;

import com.networknt.apikey.ApiKey;
import com.networknt.apikey.ApiKeyConfig;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.MiddlewareHandler;
import com.networknt.utility.MapUtil;
import com.networknt.config.Config;
import com.networknt.status.Status;
import com.networknt.utility.HashUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public class ApiKeyMiddleware implements MiddlewareHandler {
    private static final Logger LOG = LoggerFactory.getLogger(ApiKeyMiddleware.class);
    static final String API_KEY_MISMATCH = "ERR10075";

    private final ApiKeyConfig config;

    public ApiKeyMiddleware() {
        this.config = ApiKeyConfig.load();
        LOG.info("ApiKeyMiddleware is constructed.");
    }

    /**
     * This is a constructor for test cases only. Please don't use it.
     *
     * @param configName String
     */
    @Deprecated
    public ApiKeyMiddleware(String configName) {
        this.config = ApiKeyConfig.load(configName);
        LOG.info("ApiKeyMiddleware is constructed.");
    }

    @Override
    public Status execute(LightLambdaExchange exchange) {
        LOG.debug("ApiKeyMiddleware.execute starts.");
        String requestPath = exchange.getRequest().getPath();
        return handleApiKey(exchange, requestPath);
    }

    /** Verify the API key for a path that must have one. Unlike handleApiKey, a path without an entry is rejected. */
    public Status handleRequiredApiKey(LightLambdaExchange exchange, String requestPath) {
        List<ApiKey> entries = config.getPathPrefixAuths();
        if (entries == null || entries.stream().noneMatch(entry -> requestPath.startsWith(entry.getPathPrefix()))) {
            LOG.error("Unified security requires an API key but no apikey.yml entry covers path '{}'", requestPath);
            return new Status(API_KEY_MISMATCH, requestPath);
        }
        return handleApiKey(exchange, requestPath);
    }

    public Status handleApiKey(LightLambdaExchange exchange, String requestPath) {
        LOG.trace("requestPath = {}", requestPath);
        if (config.getPathPrefixAuths() != null) {
            // Check every applicable header before the first successful key can end the search.
            for (ApiKey entry : config.getPathPrefixAuths()) {
                if (requestPath.startsWith(entry.getPathPrefix())) {
                    Status error = SecurityHeaders.check(exchange.getRequest(), entry.getHeaderName());
                    if (error != null) return error;
                }
            }
            boolean matched = false;
            boolean found = false;
            // iterate all the ApiKey entries to find if any of them matches the request path.
            for (ApiKey apiKey : config.getPathPrefixAuths()) {
                if (requestPath.startsWith(apiKey.getPathPrefix())) {
                    found = true;
                    // found the matched prefix, validate the apiKey by getting the header and compare.
                    var headers = exchange.getRequest().getHeaders();
                    if (headers == null) {
                        continue;
                    }
                    Optional<String> optionalKey = MapUtil.getValueIgnoreCase(headers, apiKey.getHeaderName());
                    if (optionalKey.isEmpty()) {
                        continue;
                    }
                    if (config.isHashEnabled()) {
                        // hash the apiKey and compare with the one in the config.
                        try {
                            matched = HashUtil.validatePassword(optionalKey.get().toCharArray(), apiKey.getApiKey());
                            if (matched) {
                                LOG.trace("Found valid apiKey with prefix = '{}' headerName = '{}'", apiKey.getPathPrefix(), apiKey.getHeaderName());
                                break;
                            }
                        } catch (Exception e) {
                            // there is no way to get here as the validatePassword will not throw any exception.
                            LOG.error("Exception:", e);
                        }
                    } else {
                        // if not hash enabled, then compare the apiKey directly.
                        if (apiKey.getApiKey().equals(optionalKey.get())) {
                            LOG.trace("Found matched apiKey with prefix = {} headerName = {}", apiKey.getPathPrefix(), apiKey.getHeaderName());
                            matched = true;
                            break;
                        }
                    }
                }
            }
            if (!found) {
                // the request path is no in the configuration, consider pass and go to the next handler.
                return successMiddlewareStatus();
            }
            if (!matched) {
                // at this moment, if not matched, then return an error message.
                LOG.error("Could not find matched APIKEY for request path '{}'", requestPath);
                LOG.trace("ApiKeyMiddleware.execute ends with an error.");
                return new Status(API_KEY_MISMATCH, requestPath);
            }
        }
        return successMiddlewareStatus();
    }

    @Override
    public boolean isEnabled() {
        return config.isEnabled();
    }
}
