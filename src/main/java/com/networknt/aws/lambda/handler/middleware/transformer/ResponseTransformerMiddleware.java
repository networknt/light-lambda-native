package com.networknt.aws.lambda.handler.middleware.transformer;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.restrans.ResponseTransformerConfig;
import com.networknt.rule.RuleConstants;
import com.networknt.rule.RuleExecutor;
import com.networknt.service.SingletonServiceFactory;
import com.networknt.status.Status;
import com.networknt.utility.ConfigUtils;
import com.networknt.utility.MapUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.networknt.aws.lambda.handler.middleware.audit.AuditMiddleware.AUDIT_ATTACHMENT_KEY;

public class ResponseTransformerMiddleware extends AbstractTransformerMiddleware {
    private final ResponseTransformerConfig config;
    private static final Logger LOG = LoggerFactory.getLogger(ResponseTransformerMiddleware.class);
    private static final String RESPONSE_TRANSFORM = "res-tra";
    private static final String RESPONSE_HEADERS = "responseHeaders";
    private static final String REQUEST_HEADERS = "requestHeaders";
    private static final String RESPONSE_BODY = "responseBody";
    private static final String REMOVE = "remove";
    private static final String UPDATE = "update";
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
    public Status execute(LightLambdaExchange exchange) {
        if (LOG.isDebugEnabled()) LOG.trace("ResponseTransformerMiddleware.execute starts.");
        APIGatewayProxyRequestEvent readOnlyRequest = exchange.getReadOnlyRequest();
        String requestPath = readOnlyRequest.getPath();
        if (config.getAppliedPathPrefixes() != null && config.getAppliedPathPrefixes().stream().anyMatch(requestPath::startsWith)) {
            String responseBody = exchange.getResponse().getBody();
            LOG.trace("original response body = {}", responseBody);

            // call the rule engine to transform the response body and response headers. The input contains all the request
            // and response elements.
            String method = readOnlyRequest.getHttpMethod();
            Map<String, Object> auditInfo = (Map<String, Object>)exchange.getAttachment(AUDIT_ATTACHMENT_KEY);
            Map<String, Object> objMap = new HashMap<>();
            objMap.put(REQUEST_HEADERS,  readOnlyRequest.getHeaders());
            objMap.put(RESPONSE_HEADERS, readOnlyRequest.getHeaders());
            objMap.put(QUERY_PARAMETERS, readOnlyRequest.getQueryStringParameters());
            objMap.put(PATH_PARAMETERS,  readOnlyRequest.getPathParameters());
            objMap.put(METHOD, method);
            objMap.put(REQUEST_PATH, readOnlyRequest.getPath());
            if (method.equalsIgnoreCase(POST)
                    || method.equalsIgnoreCase(PUT)
                    || method.equalsIgnoreCase(PATCH)) {
                String requestBody = readOnlyRequest.getBody();
                objMap.put(REQUEST_BODY, requestBody);
            }
            if (responseBody != null) {
                objMap.put(RESPONSE_BODY, responseBody);
            }
            objMap.put(AUDIT_INFO, auditInfo);
            objMap.put(STATUS_CODE, exchange.getStatusCode());

            // Check that the RuleExecutor is loaded. If it is not available, log an error and continue
            // without applying any response transformation (middleware will still return success).
            RuleExecutor ruleExecutor = SingletonServiceFactory.getBean(RuleExecutor.class);
            if(ruleExecutor == null) {
                LOG.error("ruleExecutor is null");
            } else {
                Map<String, Object> endpointRules = ruleExecutor.getEndpointRules();
                if (endpointRules == null) {
                    LOG.error("ruleExecutor.getEndpointRules() is null");
                } else {
                    // Grab ServiceEntry from config
                    String lookupMethod = method.toLowerCase(Locale.ROOT);
                    String endpoint = ConfigUtils.toInternalKey(lookupMethod, requestPath);
                    LOG.debug("request endpoint: {}", endpoint);
                    String serviceEntry = ConfigUtils.findServiceEntry(lookupMethod, requestPath, endpointRules);
                    LOG.debug("request serviceEntry: {}", serviceEntry);

                    // get the rules (maybe multiple) based on the endpoint.
                    Map<String, List> serviceEntryRules = (Map<String, List>) endpointRules.get(serviceEntry);
                    if (serviceEntryRules == null) {
                        if (LOG.isDebugEnabled())
                            LOG.debug("serviceEntryRules iS NULL");
                        // if there is no endpoint rules, we will not do any transformation.
                        return successMiddlewareStatus();
                    } else {
                        if (LOG.isDebugEnabled())
                            LOG.debug("serviceEntryRules: {}", serviceEntryRules.get(RESPONSE_TRANSFORM).size());
                    }

                    boolean finalResult = true;
                    List<String> responseTransformRules = serviceEntryRules.get(RESPONSE_TRANSFORM);
                    Map<String, Object> result = null;
                    // iterate the rules and execute them in sequence. Break only if one rule is successful.
                    for(String ruleId: responseTransformRules) {
                        try {
                            result = ruleExecutor.getRuleEngine().executeRule(ruleId, objMap);
                            boolean res = (Boolean) result.get(RuleConstants.RESULT);
                            if (!res) {
                                finalResult = false;
                                break;
                            }
                        } catch (Exception e) {
                            LOG.error("Exception:", e);
                            finalResult = false;
                            break;
                        }
                    }
                    if (finalResult && result != null) {
                        for (Map.Entry<String, Object> entry : result.entrySet()) {
                            LOG.trace("key = {} value = {}", entry.getKey(), entry.getValue());

                            // you can only update the response headers and response body in the transformation.
                            switch (entry.getKey()) {
                                case RESPONSE_HEADERS:
                                    // if responseHeaders object is null, ignore it.
                                    Map<String, Object> responseHeaders = (Map) result.get(RESPONSE_HEADERS);
                                    if (responseHeaders != null) {
                                        // manipulate the response headers.
                                        List<String> removeList = (List) responseHeaders.get(REMOVE);
                                        if (removeList != null) {
                                            removeList.forEach(s -> MapUtil.delValueIgnoreCase(exchange.getResponse().getHeaders(), s));
                                        }
                                        Map<String, Object> updateMap = (Map) responseHeaders.get(UPDATE);
                                        if (updateMap != null) {
                                            updateMap.forEach((k, v) -> exchange.getResponse().getHeaders().put(k, (String) v));
                                        }
                                    }
                                    break;
                                case RESPONSE_BODY:
                                    responseBody = (String) result.get(RESPONSE_BODY);
                                    if (responseBody != null) {
                                        exchange.getResponse().setBody(responseBody);
                                    }
                                    break;
                            }
                        }
                    }
                }
            }
        }
        if (LOG.isDebugEnabled()) LOG.trace("ResponseTransformerInterceptor.handleRequest ends.");
        return successMiddlewareStatus();
    }

    @Override
    public boolean isEnabled() {
        return config.isEnabled();
    }

}
