package com.networknt.aws.lambda.handler.middleware.security;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.handler.Handler;
import com.networknt.aws.lambda.handler.LambdaHandler;
import com.networknt.aws.lambda.handler.MiddlewareHandler;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.networknt.config.ConfigException;
import com.networknt.security.SecurityConfig;
import com.networknt.security.UnifiedPathPrefixAuth;
import com.networknt.security.UnifiedSecurityConfig;
import com.networknt.status.Status;
import com.networknt.utility.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

public class UnifiedSecurityMiddleware implements MiddlewareHandler {
    private static final Logger LOG = LoggerFactory.getLogger(UnifiedSecurityMiddleware.class);
    static final String BASIC = "basic";
    static final String API_KEY = "apikey";
    static final String JWT = "jwt";
    static final String SWT = "swt";
    static final String MISSING_AUTH_TOKEN = "ERR10002";
    static final String INVALID_AUTHORIZATION_HEADER = "ERR12003";
    static final String HANDLER_UNAVAILABLE = "ERR10101";
    static final String MISSING_PATH_PREFIX_AUTH = "ERR10078";
    private final UnifiedSecurityConfig config;
    private final SecurityConfig securityConfig;

    public UnifiedSecurityMiddleware() {
        this(UnifiedSecurityConfig.load());
    }

    public UnifiedSecurityMiddleware(String configName) {
        this(UnifiedSecurityConfig.load(configName));
    }

    private UnifiedSecurityMiddleware(UnifiedSecurityConfig config) {
        rejectHmacProfiles(config);
        this.config = config;
        this.securityConfig = SecurityConfig.load();
        LOG.info("UnifiedSecurityMiddleware is constructed");
    }

    /** HMAC isn't supported here. Fail at startup instead of accepting requests without the required signature. */
    private static void rejectHmacProfiles(UnifiedSecurityConfig config) {
        if (!config.isEnabled() || config.getPathPrefixAuths() == null) return;
        for (UnifiedPathPrefixAuth policy : config.getPathPrefixAuths()) {
            if (policy.getHmacProfile() != null) {
                throw new ConfigException("hmacProfile is not supported by light-lambda-native. Remove it from the unified-security prefix "
                        + policy.getPrefix() + '.');
            }
        }
    }

    @Override
    public Status execute(LightLambdaExchange exchange) {
        String path = exchange.getRequest().getPath();
        // These headers belong to verified claims, even when the selected policy needs no token.
        ClaimHeaders.clearExceptSwtCredentials(exchange.getRequest(), securityConfig);
        // The router forwards the original path, so a backend could resolve a dot segment to a path with a different policy.
        if (RequestPaths.hasDotSegment(path)) {
            return reject(exchange, null, "dot segment", RequestPaths.ambiguousPathStatus());
        }
        if (config.getAnonymousPrefixes() != null && config.getAnonymousPrefixes().stream()
                .anyMatch(prefix -> RequestPaths.matchesSegments(path, prefix))) {
            SecurityHeaders.clearSwtCredentials(exchange.getRequest(), securityConfig);
            return successMiddlewareStatus();
        }
        if (config.getPathPrefixAuths() != null) {
            for (UnifiedPathPrefixAuth policy : config.getPathPrefixAuths()) {
                if (path.startsWith(policy.getPrefix())) {
                    Status status = authenticate(exchange, path, policy);
                    if (status != null && status.getStatusCode() >= 400) {
                        return reject(exchange, policy, rejectionReason(status), status);
                    }
                    return status;
                }
            }
        }
        return reject(exchange, null, "no matching policy", new Status(MISSING_PATH_PREFIX_AUTH, path));
    }

    private static String rejectionReason(Status status) {
        return switch (status.getCode()) {
            case MISSING_PATH_PREFIX_AUTH -> "no authentication method configured";
            case MISSING_AUTH_TOKEN -> "missing authentication token";
            case INVALID_AUTHORIZATION_HEADER -> "invalid or disallowed Authorization scheme or credentials";
            case HANDLER_UNAVAILABLE -> "authentication handler unavailable";
            case "ERR_AMBIGUOUS_SECURITY_HEADER" -> "ambiguous security header";
            default -> "authentication failed";
        };
    }

    private static Status reject(LightLambdaExchange exchange, UnifiedPathPrefixAuth policy, String reason, Status status) {
        // Only log configured prefixes and known schemes. The request path and status description may contain user input.
        String scheme;
        if (policy != null && policy.isApikey() && !requiresAuthorization(policy)) {
            scheme = "APIKEY";
        } else {
            String header = authorizationHeader(exchange);
            scheme = header == null ? "MISSING" : AuthorizationScheme.parse(header).name();
        }
        LOG.warn("Unified security rejected request prefix={} scheme={} reason={} code={}",
                policy == null ? "unmatched" : policy.getPrefix(), scheme, reason, status.getCode());
        return status;
    }

    private static String authorizationHeader(LightLambdaExchange exchange) {
        // Rejection logging also runs for malformed headers, including null values.
        Map<String, String> headers = exchange.getRequest().getHeaders();
        if (headers != null) {
            for (var entry : headers.entrySet()) {
                if (HeaderKey.AUTHORIZATION.equalsIgnoreCase(entry.getKey())) return entry.getValue();
            }
        }
        return null;
    }

    private static boolean requiresAuthorization(UnifiedPathPrefixAuth policy) {
        return policy.isBasic() || policy.isJwt() || policy.isSwt();
    }

    private Status authenticate(LightLambdaExchange exchange, String path, UnifiedPathPrefixAuth policy) {
        // Authorization schemes take precedence when a prefix also configures an API key.
        if (!requiresAuthorization(policy)) {
            if (policy.isApikey()) {
                Status status = invoke(API_KEY, ApiKeyMiddleware.class,
                        handler -> handler.handleRequiredApiKey(exchange, path));
                SecurityHeaders.clearSwtCredentials(exchange.getRequest(), securityConfig);
                return status;
            }
            return new Status(MISSING_PATH_PREFIX_AUTH, path);
        }

        Status headerError = SecurityHeaders.check(exchange.getRequest(), HeaderKey.AUTHORIZATION);
        if (headerError != null) return headerError;
        String authorization = authorizationHeader(exchange);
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
                SecurityHeaders.clearSwtCredentials(exchange.getRequest(), securityConfig);
                return invoke(BASIC, BasicAuthMiddleware.class,
                        handler -> handler.handleBasicAuth(exchange, path, authorization));
            }
            if (scheme == AuthorizationScheme.BEARER) {
                if (policy.isJwt() && (!policy.isSwt() || StringUtils.isJwtToken(authorization))) {
                    // A verified claim can use the same header name as an incoming SWT credential.
                    SecurityHeaders.clearSwtCredentials(exchange.getRequest(), securityConfig);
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

    private static Status handlerUnavailable() {
        // Older status catalogs map unknown codes to HTTP 400.
        return new Status(500, HANDLER_UNAVAILABLE, "AUTHENTICATION_HANDLER_UNAVAILABLE",
                "A required authentication handler is unavailable.");
    }

    private <T extends LambdaHandler> Status invoke(String alias, Class<T> type, Function<T, Status> verify) {
        LambdaHandler handler = Handler.getHandlers().get(alias);
        if (!type.isInstance(handler)) {
            LOG.error("Unified security requires {} registered as {}", type.getName(), alias);
            return handlerUnavailable();
        }
        if (!handler.isEnabled()) {
            LOG.error("Unified security requires the disabled handler {}", alias);
            return handlerUnavailable();
        }
        return verify.apply(type.cast(handler));
    }

    @Override
    public boolean isEnabled() {
        return config.isEnabled();
    }

}
