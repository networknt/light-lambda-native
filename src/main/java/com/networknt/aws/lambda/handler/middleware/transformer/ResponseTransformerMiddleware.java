package com.networknt.aws.lambda.handler.middleware.transformer;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.middleware.ExceptionUtil;
import com.networknt.aws.lambda.handler.middleware.router.RoutedResponse;
import com.networknt.restrans.ResponseTransformerConfig;
import com.networknt.rule.RuleConstants;
import com.networknt.rule.RuleExecutor;
import com.networknt.service.SingletonServiceFactory;
import com.networknt.status.Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.networknt.aws.lambda.handler.middleware.audit.AuditMiddleware.AUDIT_ATTACHMENT_KEY;

public class ResponseTransformerMiddleware extends AbstractTransformerMiddleware {
    private final ResponseTransformerConfig config;
    private static final Logger LOG = LoggerFactory.getLogger(ResponseTransformerMiddleware.class);
    private static final String RESPONSE_TRANSFORM = "res-tra";
    private static final String RESPONSE_HEADERS = "responseHeaders";
    private static final String REQUEST_HEADERS = "requestHeaders";
    private static final String RESPONSE_BODY = "responseBody";
    private static final String QUERY_PARAMETERS = "queryParameters";
    private static final String PATH_PARAMETERS = "pathParameters";
    private static final String METHOD = "method";
    private static final String REQUEST_PATH = "requestPath";
    private static final String POST = "post";
    private static final String PUT = "put";
    private static final String PATCH = "patch";
    private static final String REQUEST_BODY = "requestBody";
    private static final String AUDIT_INFO = "auditInfo";
    private static final String STATUS_CODE = "statusCode";


    public ResponseTransformerMiddleware() {
        super();
        config = ResponseTransformerConfig.load();
        LOG.info("ResponseTransformerMiddleware is constructed");
    }


    public ResponseTransformerMiddleware(String configName) {
        super();
        config = ResponseTransformerConfig.load(configName);
        LOG.info("ResponseTransformerMiddleware is constructed");
    }

    @Override
    public Phase phase() {
        return Phase.RESPONSE;
    }

    @Override
    public Status execute(LightLambdaExchange exchange) {
        APIGatewayProxyRequestEvent request = exchange.getReadOnlyRequest();
        String path = request.getPath();
        if (config.getAppliedPathPrefixes() == null || config.getAppliedPathPrefixes().stream().noneMatch(path::startsWith)) {
            return successMiddlewareStatus();
        }
        RuleExecutor executor = SingletonServiceFactory.getBean(RuleExecutor.class);
        if (executor == null) {
            return failResponse(exchange, new Status("ERR11406", RuleExecutor.class.getName()));
        }
        var response = exchange.getResponse();
        boolean opaque = RoutedResponse.hasOpaqueBody(exchange);
        String method = request.getHttpMethod();
        Map<String, Object> input = new HashMap<>();
        input.put(REQUEST_HEADERS, request.getHeaders());
        input.put(QUERY_PARAMETERS, request.getQueryStringParameters());
        input.put(PATH_PARAMETERS, request.getPathParameters());
        input.put(METHOD, method);
        input.put(REQUEST_PATH, path);
        boolean includeRequestBody = method.equalsIgnoreCase(POST) || method.equalsIgnoreCase(PUT) || method.equalsIgnoreCase(PATCH);
        input.put(AUDIT_INFO, exchange.getAttachment(AUDIT_ATTACHMENT_KEY));
        input.put(STATUS_CODE, exchange.getStatusCode());
        for (String ruleId : rulesFor(executor, method, path, RESPONSE_TRANSFORM)) {
            try {
                if (includeRequestBody && !input.containsKey(REQUEST_BODY)) {
                    input.put(REQUEST_BODY, ruleBody(request.getBody(), request.getIsBase64Encoded()));
                }
                input.put(RESPONSE_HEADERS, response.getHeaders());
                if (opaque) {
                    input.put("responseBodyBase64", response.getBody());
                } else if (response.getBody() != null) {
                    input.put(RESPONSE_BODY, ruleBody(response.getBody(), response.getIsBase64Encoded()));
                } else {
                    input.remove(RESPONSE_BODY);
                }
                Map<String, Object> result = executor.getRuleEngine().executeRule(ruleId, input);
                if (result.containsKey("validationError")) {
                    return rejectValidation(exchange, result);
                }
                // A text-only rule can silently do nothing when responseBody is absent.
                // Require explicit consent from every matching rule, even a no-op.
                if (opaque && (!Boolean.TRUE.equals(result.get("acceptOpaqueResponse"))
                        || result.get(RESPONSE_BODY) != null)) {
                    return failResponse(exchange, new Status("ERR14004"));
                }
                if (!(Boolean) result.get(RuleConstants.RESULT)) {
                    continue;
                }
                if (result.get(RESPONSE_HEADERS) != null) {
                    var headers = applyHeaders(response.getHeaders(), response.getMultiValueHeaders(),
                            (Map<String, Object>) result.get(RESPONSE_HEADERS));
                    response.setHeaders(headers.single());
                    response.setMultiValueHeaders(headers.multi());
                }
                if (result.get(RESPONSE_BODY) != null) {
                    response.setBody((String) result.get(RESPONSE_BODY));
                    response.setIsBase64Encoded(false);
                }
            } catch (Exception e) {
                LOG.error("Response transformation rule {} failed", ruleId, e);
                return failResponse(exchange, new Status("ERR14004"));
            }
        }
        return successMiddlewareStatus();
    }

    private Status failResponse(LightLambdaExchange exchange, Status error) {
        exchange.endChainWithResponse(ExceptionUtil.convert(List.of(error)));
        return error;
    }

    @Override
    public boolean isEnabled() {
        return config.isEnabled();
    }

}
