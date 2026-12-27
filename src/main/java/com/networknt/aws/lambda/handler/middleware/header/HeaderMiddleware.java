package com.networknt.aws.lambda.handler.middleware.header;

import com.networknt.aws.lambda.handler.MiddlewareHandler;
import com.networknt.header.HeaderConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

public abstract class HeaderMiddleware implements MiddlewareHandler {
    private static final Logger LOG = LoggerFactory.getLogger(HeaderMiddleware.class);
    protected String configName = HeaderConfig.CONFIG_NAME;
    protected final HeaderConfig config;

    protected HeaderMiddleware() {
        this.config = HeaderConfig.load(configName);
        LOG.info("HeaderMiddleware is constructed");
    }

    protected HeaderMiddleware(String configName) {
        this.configName = configName;
        this.config = HeaderConfig.load(configName);
        LOG.info("HeaderMiddleware is constructed with config {}", configName);
    }

    @Override
    public boolean isEnabled() {
        return config.isEnabled();
    }

    public void removeHeaders(List<String> removeList, Map<String, String> headers) {
        new HeaderMaps(headers, null).remove(removeList);
    }

    public void updateHeaders(Map<String, String> updateMap, Map<String, String> headers) {
        new HeaderMaps(headers, null).apply(null, updateMap);
    }
}
