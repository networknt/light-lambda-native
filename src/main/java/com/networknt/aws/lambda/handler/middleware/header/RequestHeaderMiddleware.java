package com.networknt.aws.lambda.handler.middleware.header;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.handler.MiddlewareHandler;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.header.HeaderConfig;
import com.networknt.status.Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class RequestHeaderMiddleware extends HeaderMiddleware implements MiddlewareHandler {
    private static final Logger LOG = LoggerFactory.getLogger(RequestHeaderMiddleware.class);

    public RequestHeaderMiddleware() {
        super();
        LOG.info("RequestHeaderMiddleware is constructed");
    }

    /**
     * Constructor with configuration for testing purpose only
     *
     * @param configName String
     */
    public RequestHeaderMiddleware(String configName) {
        super(configName);
        LOG.info("RequestHeaderMiddleware is constructed with config {}", configName);
    }

    @Override
    public Status execute(final LightLambdaExchange exchange) {
        LOG.trace("RequestHeaderMiddleware.executeMiddleware starts.");
        APIGatewayProxyRequestEvent requestEvent = exchange.getRequest();
        if (requestEvent != null) {
            var headers = HeaderMaps.copyOf(requestEvent.getHeaders(), requestEvent.getMultiValueHeaders());
            if (config.getMappedConfig().get(HeaderConfig.REQUEST) instanceof java.util.Map<?, ?>) {
                headers.apply(config.getRequestRemoveList(), config.getRequestUpdateMap());
            }
            var prefixes = config.getPathPrefixHeader();
            if (prefixes != null) {
                String path = requestEvent.getPath();
                for (var entry : prefixes.entrySet()) {
                    if (path != null && path.startsWith(entry.getKey())) {
                        var rule = entry.getValue().getRequest();
                        if (rule != null) headers.apply(rule.getRemove(), rule.getUpdate());
                    }
                }
            }
            requestEvent.setHeaders(headers.single());
            requestEvent.setMultiValueHeaders(headers.multi());
        }
        LOG.trace("RequestHeaderMiddleware.executeMiddleware ends.");
        return successMiddlewareStatus();
    }
}
