package com.networknt.aws.lambda.handler.middleware.header;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.header.HeaderConfig;
import com.networknt.status.Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ResponseHeaderMiddleware extends HeaderMiddleware {

    private static final Logger LOG = LoggerFactory.getLogger(ResponseHeaderMiddleware.class);

    public ResponseHeaderMiddleware() {
        super();
        LOG.info("ResponseHeaderMiddleware is constructed");
    }

    /**
     * Constructor with configuration for testing purpose only
     *
     * @param configName String
     */
    public ResponseHeaderMiddleware(String configName) {
        super(configName);
        LOG.info("ResponseHeaderMiddleware is constructed with config {}", configName);
    }

    @Override
    public Phase phase() {
        return Phase.RESPONSE;
    }

    @Override
    public Status execute(LightLambdaExchange exchange) {
        LOG.trace("ResponseHeaderMiddleware.executeMiddleware starts.");
        APIGatewayProxyResponseEvent responseEvent = exchange.getResponse();
        if (responseEvent != null) {
            var headers = HeaderMaps.copyOf(responseEvent.getHeaders(), responseEvent.getMultiValueHeaders());
            if (config.getMappedConfig().get(HeaderConfig.RESPONSE) instanceof java.util.Map<?, ?>) {
                headers.apply(config.getResponseRemoveList(), config.getResponseUpdateMap());
            }
            var prefixes = config.getPathPrefixHeader();
            if (prefixes != null) {
                String path = exchange.getReadOnlyRequest().getPath();
                for (var entry : prefixes.entrySet()) {
                    if (path != null && path.startsWith(entry.getKey())) {
                        var rule = entry.getValue().getResponse();
                        if (rule != null) headers.apply(rule.getRemove(), rule.getUpdate());
                    }
                }
            }
            responseEvent.setHeaders(headers.single());
            responseEvent.setMultiValueHeaders(headers.multi());
        }
        LOG.trace("ResponseHeaderMiddleware.executeMiddleware ends.");
        return successMiddlewareStatus();
    }
}
