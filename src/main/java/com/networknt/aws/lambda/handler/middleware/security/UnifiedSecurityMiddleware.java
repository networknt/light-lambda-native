package com.networknt.aws.lambda.handler.middleware.security;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.handler.Handler;
import com.networknt.aws.lambda.handler.LambdaHandler;
import com.networknt.aws.lambda.handler.MiddlewareHandler;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.networknt.utility.MapUtil;
import com.networknt.security.UnifiedPathPrefixAuth;
import com.networknt.security.UnifiedSecurityConfig;
import com.networknt.status.Status;
import com.networknt.utility.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

public class UnifiedSecurityMiddleware implements MiddlewareHandler {
    private static final Logger LOG = LoggerFactory.getLogger(UnifiedSecurityMiddleware.class);
    static final String BASIC = "basic";
    static final String API_KEY = "apikey";
    static final String JWT = "jwt";
    static final String SWT = "swt";
    static final String MISSING_AUTH_TOKEN = "ERR10002";
    static final String INVALID_AUTHORIZATION_HEADER = "ERR12003";
    static final String HANDLER_NOT_FOUND = "ERR11200";
    static final String MISSING_PATH_PREFIX_AUTH = "ERR10078";
    private final UnifiedSecurityConfig config;

    public UnifiedSecurityMiddleware() {
        this.config = UnifiedSecurityConfig.load();
        LOG.info("UnifiedSecurityMiddleware is constructed");
    }

    public UnifiedSecurityMiddleware(String configName) {
        this.config = UnifiedSecurityConfig.load(configName);
        LOG.info("UnifiedSecurityMiddleware is constructed");
    }

    @Override
    public Status execute(LightLambdaExchange exchange) {
        String path = exchange.getRequest().getPath();
        if (config.getAnonymousPrefixes() != null && config.getAnonymousPrefixes().stream().anyMatch(path::startsWith)) {
            return successMiddlewareStatus();
        }
        if (config.getPathPrefixAuths() != null) {
            for (UnifiedPathPrefixAuth policy : config.getPathPrefixAuths()) {
                if (path.startsWith(policy.getPrefix())) {
                    return authenticate(exchange, path, policy);
                }
            }
        }
        return new Status(MISSING_PATH_PREFIX_AUTH, path);
    }

    private Status authenticate(LightLambdaExchange exchange, String path, UnifiedPathPrefixAuth policy) {
        // Authorization schemes take precedence when a prefix also configures an API key.
        if (!policy.isBasic() && !policy.isJwt() && !policy.isSwt()) {
            if (policy.isApikey()) {
                return invoke(API_KEY, ApiKeyMiddleware.class, handler -> handler.handleApiKey(exchange, path));
            }
            return new Status(MISSING_PATH_PREFIX_AUTH, path);
        }

        String authorization = Optional.ofNullable(exchange.getRequest().getHeaders())
                .flatMap(headers -> MapUtil.getValueIgnoreCase(headers, HeaderKey.AUTHORIZATION)).orElse(null);
        if (authorization == null) {
            Status status = new Status(MISSING_AUTH_TOKEN);
            if (policy.isBasic()) {
                exchange.setInitialResponse(new APIGatewayProxyResponseEvent()
                        .withHeaders(new HashMap<>(Map.of(HeaderKey.WWW_AUTHENTICATE, "Basic realm=\"Default Realm\"")))
                        .withStatusCode(status.getStatusCode())
                        .withIsBase64Encoded(false)
                        .withBody(status.toString()));
            }
            return status;
        }

        AuthorizationScheme scheme = AuthorizationScheme.parse(authorization);
        if (AuthorizationScheme.hasCredentials(authorization, scheme)) {
            if (scheme == AuthorizationScheme.BASIC && policy.isBasic()) {
                return invoke(BASIC, BasicAuthMiddleware.class,
                        handler -> handler.handleBasicAuth(exchange, path, authorization));
            }
            if (scheme == AuthorizationScheme.BEARER) {
                if (policy.isJwt() && (!policy.isSwt() || StringUtils.isJwtToken(authorization))) {
                    return invoke(JWT, JwtVerifyMiddleware.class,
                            handler -> handler.handleJwt(exchange, policy.getPrefix(), path, policy.getJwkServiceIds()));
                }
                if (policy.isSwt()) {
                    return invoke(SWT, SwtVerifyMiddleware.class,
                            handler -> handler.handleSwt(exchange, path, policy.getSwtServiceIds()));
                }
            }
        }
        return new Status(INVALID_AUTHORIZATION_HEADER, scheme == AuthorizationScheme.UNKNOWN ? "unknown" : scheme.name());
    }

    private <T extends LambdaHandler> Status invoke(String alias, Class<T> type, Function<T, Status> verify) {
        LambdaHandler handler = Handler.getHandlers().get(alias);
        if (!type.isInstance(handler)) {
            LOG.error("Unified security requires {} registered as {}", type.getName(), alias);
            return new Status(HANDLER_NOT_FOUND, type.getName() + "@" + alias);
        }
        if (!handler.isEnabled()) {
            LOG.error("Unified security requires the disabled handler {}", alias);
            return disabledMiddlewareStatus();
        }
        return verify.apply(type.cast(handler));
    }

    @Override
    public boolean isEnabled() {
        return config.isEnabled();
    }

}
