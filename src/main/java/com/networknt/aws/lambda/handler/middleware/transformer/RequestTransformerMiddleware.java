package com.networknt.aws.lambda.handler.middleware.transformer;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.networknt.aws.lambda.utility.HeaderValue;
import com.networknt.config.JsonMapper;
import com.networknt.reqtrans.RequestTransformerConfig;
import com.networknt.rule.RuleConstants;
import com.networknt.rule.RuleExecutor;
import com.networknt.service.SingletonServiceFactory;
import com.networknt.status.Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.networknt.aws.lambda.handler.middleware.audit.AuditMiddleware.AUDIT_ATTACHMENT_KEY;

public class RequestTransformerMiddleware extends AbstractTransformerMiddleware {
    private static final Logger LOG = LoggerFactory.getLogger(RequestTransformerMiddleware.class);
    static final String REQUEST_TRANSFORM = "req-tra";
    private static final String STATUS_SERVICE_NOT_FOUND = "ERR11406";

    private final RequestTransformerConfig config;

    public RequestTransformerMiddleware() {
        super();
        config = RequestTransformerConfig.load();
        LOG.info("RequestTransformerMiddleware is constructed");
    }

    /**
     * Constructor with configuration for testing purpose only
     *
     * @param configName name of the configuration to load
     */
    public RequestTransformerMiddleware(String configName) {
        super();
        config = RequestTransformerConfig.load(configName);
        LOG.info("RequestTransformerMiddleware is constructed");
    }

    @Override
    public Status execute(LightLambdaExchange exchange) {
        var request = exchange.getRequest();
        String path = request.getPath();
        if (config.getAppliedPathPrefixes() == null || config.getAppliedPathPrefixes().stream().noneMatch(path::startsWith)) {
            return successMiddlewareStatus();
        }
        RuleExecutor executor = SingletonServiceFactory.getBean(RuleExecutor.class);
        if (executor == null) {
            return new Status(STATUS_SERVICE_NOT_FOUND, RuleExecutor.class.getName());
        }
        String method = request.getHttpMethod();
        Map<String, Object> input = new HashMap<>();
        input.put("auditInfo", exchange.getAttachment(AUDIT_ATTACHMENT_KEY));
        input.put("method", method);
        input.put("pathParameters", request.getPathParameters());
        for (String ruleId : rulesFor(executor, method, path, REQUEST_TRANSFORM)) {
            try {
                input.put("requestHeaders", request.getHeaders());
                // Rules may edit the input map in place before returning a replacement query.
                var current = request.getQueryStringParameters();
                Map<String, String> originalQuery = current == null ? Map.of() : new HashMap<>(current);
                input.put("queryParameters", current);
                input.put("requestPath", request.getPath());
                if (method.equalsIgnoreCase("post") || method.equalsIgnoreCase("put") || method.equalsIgnoreCase("patch")) {
                    if (request.getBody() == null) {
                        input.remove("requestBody");
                    } else {
                        input.put("requestBody", ruleBody(request.getBody(), request.getIsBase64Encoded()));
                    }
                }
                Map<String, Object> result = executor.getRuleEngine().executeRule(ruleId, input);
                if (result.containsKey("validationError")) {
                    return validationError(result);
                }
                if (!(Boolean) result.get(RuleConstants.RESULT)) {
                    continue;
                }
                if (result.containsKey("responseBody")) {
                    var response = new APIGatewayProxyResponseEvent()
                            .withHeaders(new HashMap<>(Map.of(HeaderKey.CONTENT_TYPE, HeaderValue.APPLICATION_JSON)))
                            .withStatusCode(Objects.requireNonNullElse((Integer) result.get("statusCode"), 200))
                            .withBody((String) result.get("responseBody"))
                            .withIsBase64Encoded(false);
                    exchange.setDirectResponse(response);
                    return successMiddlewareStatus();
                }
                if (result.containsKey("requestPath")) {
                    request.setPath((String) result.get("requestPath"));
                }
                if (result.get("queryString") != null) {
                    var parameters = JsonMapper.string2Map((String) result.get("queryString"));
                    replaceQuery(request, originalQuery, parameters);
                }
                if (result.get("requestHeaders") != null) {
                    var headers = applyHeaders(request.getHeaders(), request.getMultiValueHeaders(),
                            (Map<String, Object>) result.get("requestHeaders"));
                    request.setHeaders(headers.single());
                    request.setMultiValueHeaders(headers.multi());
                }
                if (result.containsKey("requestBody")) {
                    request.setBody((String) result.get("requestBody"));
                    request.setIsBase64Encoded(false);
                }
            } catch (Exception e) {
                LOG.error("Request transformation rule {} failed", ruleId, e);
                return new Status("ERR14004");
            }
        }
        return successMiddlewareStatus();
    }

    private static void replaceQuery(APIGatewayProxyRequestEvent request, Map<String, String> original,
                                     Map<String, Object> parameters) {
        var previous = request.getMultiValueQueryStringParameters();
        var paths = request.getPathParameters();
        var single = new HashMap<String, String>();
        var multi = new HashMap<String, List<String>>();
        boolean needsMulti = previous != null;
        for (var entry : parameters.entrySet()) {
            String name = entry.getKey();
            Object value = entry.getValue();
            if (value instanceof List<?> values) {
                if (values.isEmpty()) continue;
                var strings = values.stream().map(Object::toString).toList();
                single.put(name, strings.getLast());
                multi.put(name, strings);
                needsMulti = true;
            } else {
                String text = value.toString();
                single.put(name, text);
                // Handler also exposes route variables to rules as single-value query parameters.
                if (text.equals(original.get(name))) {
                    if (previous != null && previous.containsKey(name)) {
                        multi.put(name, previous.get(name));
                        continue;
                    }
                    if (paths != null && text.equals(paths.get(name))) continue;
                }
                multi.put(name, List.of(text));
            }
        }
        request.setQueryStringParameters(single);
        if (needsMulti) request.setMultiValueQueryStringParameters(multi);
    }

    @Override
    public boolean isEnabled() {
        return config.isEnabled();
    }

}
