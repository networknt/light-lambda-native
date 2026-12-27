package com.networknt.aws.lambda.handler.middleware.transformer;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.MiddlewareHandler;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.networknt.aws.lambda.utility.HeaderValue;
import com.networknt.aws.lambda.handler.middleware.header.HeaderMaps;
import com.networknt.config.JsonMapper;
import com.networknt.rule.RuleExecutor;
import com.networknt.service.SingletonServiceFactory;
import com.networknt.status.Status;
import com.networknt.status.StatusSerializer;
import com.networknt.utility.ConfigUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public abstract class AbstractTransformerMiddleware implements MiddlewareHandler {
    private static final Logger LOG = LoggerFactory.getLogger(AbstractTransformerMiddleware.class);

    // Both transformer phases share the endpoint map until the rule configuration is reloaded.
    private static volatile Map<String, Object> validatedEndpoints;

    public AbstractTransformerMiddleware() {
        LOG.info("AbstractTransformerMiddleware is constructed");
    }

    public static Map<String, String> convertMapValueToString(Map<String, Object> originalMap) {
        Map<String, String> convertedMap = new HashMap<>();
        for (Map.Entry<String, Object> entry : originalMap.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue().toString(); // Convert Object to String
            convertedMap.put(key, value);
        }
        return convertedMap;
    }

    protected static List<String> rulesFor(RuleExecutor executor, String method, String path, String phase) {
        Map<String, Object> endpoints = executor.getEndpointRules();
        if (endpoints == null) {
            LOG.error("RuleExecutor endpoint rules are null");
            return List.of();
        }
        return findRules(endpoints, method, path, phase);
    }

    private static synchronized void validateEndpoints(Map<String, Object> endpoints) {
        if (validatedEndpoints == endpoints) {
            return;
        }
        for (String rawKey : endpoints.keySet()) {
            String key = rawKey.trim();
            int separator = key.lastIndexOf(ConfigUtils.DELIMITOR);
            if (separator < 0 || separator == key.length() - 1) {
                LOG.error("Ignoring transformer rule key '{}' without a method. Expected path@method", rawKey);
            }
        }
        validatedEndpoints = endpoints;
    }

    static List<String> findRules(Map<String, Object> endpoints, String method, String path, String phase) {
        if (validatedEndpoints != endpoints) {
            validateEndpoints(endpoints);
        }
        // Preserve the configured order and match paths only at segment boundaries.
        for (var endpoint : endpoints.entrySet()) {
            String key = endpoint.getKey().trim();
            int separator = key.lastIndexOf(ConfigUtils.DELIMITOR);
            if (separator < 0 || !method.equalsIgnoreCase(key.substring(separator + 1))) {
                continue;
            }
            String prefix = key.substring(0, separator);
            if (path.startsWith(prefix) && (path.length() == prefix.length() || path.charAt(prefix.length()) == '/')) {
                Map<String, List<String>> rules = (Map<String, List<String>>) endpoint.getValue();
                List<String> ids = rules == null ? null : rules.get(phase);
                return ids == null ? List.of() : ids;
            }
        }
        return List.of();
    }

    protected static Status validationError(Map<String, Object> result) {
        Status status = JsonMapper.fromJson((String) result.get("errorMessage"), Status.class);
        if (status == null || status.getSeverity() == null || !status.getSeverity().startsWith("ERR")
                || status.getCode() == null || !status.getCode().startsWith("ERR")
                || status.getStatusCode() < 400 || status.getStatusCode() > 599) {
            throw new IllegalArgumentException("Expected an error status from validation rule");
        }
        return status;
    }

    protected static Status rejectValidation(LightLambdaExchange exchange, Map<String, Object> result) {
        // Prefer the serialized Lambda Status when a rule supplies both formats.
        Status status;
        try {
            status = validationError(result);
        } catch (RuntimeException notStatus) {
            if (!(result.get("errorMessage") instanceof String body)
                    || !(result.get("statusCode") instanceof Integer code) || code < 400 || code > 599) {
                throw new IllegalArgumentException("Expected a validation error body and HTTP error status", notStatus);
            }
            exchange.endChainWithResponse(ruleResponse(result, code, body));
            // Mark the exchange failed without serializing the rule's body into a second envelope.
            return new Status(code, "ERR_VALIDATION", "Rule validation failed", "Validation error", "ERROR");
        }
        // Preserve extension fields and JSON escaping unless the service supplies its own serializer.
        StatusSerializer serializer = SingletonServiceFactory.getBean(StatusSerializer.class);
        String body = serializer == null ? (String) result.get("errorMessage") : serializer.serializeStatus(status);
        exchange.endChainWithResponse(ruleResponse(Map.of(), status.getStatusCode(), body));
        return status;
    }

    protected static APIGatewayProxyResponseEvent ruleResponse(Map<String, Object> result, int code, String body) {
        String type = (String) result.get("contentType");
        if (type == null || type.isBlank()) {
            type = HeaderValue.APPLICATION_JSON;
        }
        return new APIGatewayProxyResponseEvent()
                .withHeaders(new HashMap<>(Map.of(HeaderKey.CONTENT_TYPE, type)))
                .withStatusCode(code)
                .withBody(body)
                .withIsBase64Encoded(false);
    }

    protected static Map<String, String> applyHeaders(Map<String, String> headers, Map<String, Object> changes) {
        return applyHeaders(headers, null, changes).single();
    }

    @SuppressWarnings("unchecked")
    protected static HeaderMaps applyHeaders(Map<String, String> headers, Map<String, List<String>> multi,
                                             Map<String, Object> changes) {
        List<String> remove = (List<String>) changes.get("remove");
        Map<String, String> update = (Map<String, String>) changes.get("update");
        if (headers == null && update != null && !update.isEmpty()) {
            headers = Map.of();
        }
        var result = HeaderMaps.copyOf(headers, multi);
        // Transformers emit the rule's spelling even when an existing key differs only in case.
        if (update != null) result.remove(update.keySet());
        result.apply(remove, update);
        return result;
    }

    // Decode only the rule input. An untouched event must retain its original bytes and encoding flag.
    static String ruleBody(String body, Boolean encoded) {
        return body != null && Boolean.TRUE.equals(encoded)
                ? new String(Base64.getDecoder().decode(body), StandardCharsets.UTF_8)
                : body;
    }
}
