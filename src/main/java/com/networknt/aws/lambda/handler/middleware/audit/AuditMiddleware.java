package com.networknt.aws.lambda.handler.middleware.audit;

import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.EvaluationListener;
import com.jayway.jsonpath.JsonPath;
import com.networknt.audit.AuditConfig;
import com.networknt.aws.lambda.handler.MiddlewareHandler;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.app.LambdaAppConfig;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.networknt.config.Config;
import com.networknt.config.JsonMapper;
import com.networknt.mask.Mask;
import com.networknt.status.Status;
import com.networknt.utility.MapUtil;
import com.networknt.utility.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * This middleware is responsible for auditing the request and response. it will wire in the end of the response chain and output the
 * information collected in the audit attachment in the exchange to an audit log file. There are several middleware handlers will be
 * responsible to update the attachment in the exchange.
 *
 */
public class AuditMiddleware implements MiddlewareHandler {
    private static final Logger LOG = LoggerFactory.getLogger(AuditMiddleware.class);
    public static final LightLambdaExchange.Attachable<Map> AUDIT_ATTACHMENT_KEY = LightLambdaExchange.Attachable.createAttachable(Map.class);
    static final String STATUS_CODE = "statusCode";
    static final String RESPONSE_TIME = "responseTime";
    static final String TIMESTAMP = "timestamp";
    static final String MASK_KEY = "audit";
    static final String REQUEST_BODY_KEY = "requestBody";
    static final String RESPONSE_BODY_KEY = "responseBody";
    private static final String BASE64_BODY_OMITTED = "[base64 body omitted]";
    static final String QUERY_PARAMETERS_KEY = "queryParameters";
    static final String PATH_PARAMETERS_KEY = "pathParameters";
    static final String REQUEST_COOKIES_KEY = "requestCookies";
    static final String SERVICE_ID_KEY = "serviceId";
    static final String INVALID_CONFIG_VALUE_CODE = "ERR10060";

    private final String serviceId;
    private DateTimeFormatter dateTimeFormatter;
    private final AuditConfig config;

    public AuditMiddleware() {
        LOG.info("AuditMiddleware is constructed.");
        config = AuditConfig.load();
        // get the serviceId from the proxy config
        LambdaAppConfig proxyConfig = LambdaAppConfig.load();
        serviceId = proxyConfig.getLambdaAppId();
        String timestampFormat = config.getTimestampFormat();
        if (!StringUtils.isBlank(timestampFormat)) {
            try {
                dateTimeFormatter = DateTimeFormatter.ofPattern(timestampFormat)
                        .withZone(ZoneId.systemDefault());
            } catch (IllegalArgumentException e) {
                LOG.error(new Status(INVALID_CONFIG_VALUE_CODE, timestampFormat, "timestampFormat", "audit.yml").toString());
            }
        }
    }

    @Override
    public Phase phase() {
        return Phase.AUDIT;
    }

    @Override
    public Status execute(LightLambdaExchange exchange) {
        LOG.debug("AuditMiddleware.execute starts.");
        // as there is no way to write a separate audit log file in Lambda, we will skip this handler.
        Map<String, Object> auditInfo = (Map<String, Object>)exchange.getAttachment(AUDIT_ATTACHMENT_KEY);
        Map<String, Object> auditMap = new LinkedHashMap<>();
        final long start = System.currentTimeMillis();
        // add audit timestamp
        if (dateTimeFormatter != null) {
            auditMap.put(TIMESTAMP, dateTimeFormatter.format(Instant.now()));
        } else {
            auditMap.put(TIMESTAMP, System.currentTimeMillis());
        }


        // dump audit info fields according to config
        boolean needAuditData = auditInfo != null && config.hasAuditList();
        if (needAuditData) {
            auditFields(auditInfo, auditMap);
        }

        // dump request header, request body, path parameters, query parameters and request cookies according to config
        auditRequest(exchange, auditMap, config);

        // dump serviceId from server.yml
        if (config.hasAuditList() && config.getAuditList().contains(SERVICE_ID_KEY)) {
            auditServiceId(auditMap);
        }
        if(config.isStatusCode() || config.isResponseTime()) {
            exchange.addResponseCompleteListener(finalExchange -> {
                try {
                    auditCompletedResponse(finalExchange, auditMap, start);
                } catch (RuntimeException e) {
                    // Exception messages may contain response data.
                    LOG.warn("Response audit failed ({})", e.getClass().getName());
                }
            });
        } else {
            logAuditMsg(JsonMapper.toJson(auditMap));
        }
        if(LOG.isDebugEnabled()) LOG.debug("AuditMiddleware.execute ends.");
        return successMiddlewareStatus();
    }

    private void auditCompletedResponse(LightLambdaExchange exchange, Map<String, Object> auditMap, long start) {
        if (config.isStatusCode()) {
            auditMap.put(STATUS_CODE, exchange.getStatusCode());
        }
        if (config.isResponseTime()) {
            auditMap.put(RESPONSE_TIME, System.currentTimeMillis() - start);
        }

        Map<String, Object> auditInfo = (Map<String, Object>)exchange.getAttachment(AUDIT_ATTACHMENT_KEY);

        if (auditInfo != null && config.getAuditList() != null) {
            for (String name : config.getAuditList()) {
                if (config.isMask() && isBodyField(name)) continue;
                Object object = auditInfo.get(name);
                if (object != null) {
                    auditMap.put(name, object);
                }
            }
        }
        // audit the response body.
        if (config.getAuditList() != null && config.getAuditList().contains(RESPONSE_BODY_KEY)) {
            auditResponseBody(exchange, auditMap);
        }

        if (config.isAuditOnError()) {
            if (exchange.getStatusCode() >= 400)
                logAuditMsg(JsonMapper.toJson(auditMap));
        } else {
            logAuditMsg(JsonMapper.toJson(auditMap));
        }
    }

    private void logAuditMsg(String auditMsg) {
        config.getAuditFunc().accept(auditMsg);
    }

    private void auditFields(Map<String, Object> auditInfo, Map<String, Object> auditMap) {
        for (String name : config.getAuditList()) {
            if (config.isMask() && isBodyField(name)) continue;
            Object value = auditInfo.get(name);
            boolean needApplyMask = config.isMask() && value instanceof String;
            auditMap.put(name, needApplyMask ? Mask.maskRegex((String) value, MASK_KEY, name) : value);
        }
    }

    private void auditRequest(LightLambdaExchange exchange, Map<String, Object> auditMap, AuditConfig config) {
        if (config.hasHeaderList()) {
            auditHeader(exchange, auditMap);
        }
        if (!config.hasAuditList()) {
            return;
        }
        for (String key : config.getAuditList()) {
            switch (key) {
                case REQUEST_BODY_KEY:
                    auditRequestBody(exchange, auditMap);
                    break;
                case QUERY_PARAMETERS_KEY:
                    auditQueryParameters(exchange, auditMap);
                    break;
                case PATH_PARAMETERS_KEY:
                    auditPathParameters(exchange, auditMap);
                    break;
            }
        }
    }

    private void auditHeader(LightLambdaExchange exchange, Map<String, Object> auditMap) {
        for (String name : config.getHeaderList()) {
            Optional<String> optionalValue = MapUtil.getValueIgnoreCase(exchange.getRequest().getHeaders(), name);
            if(optionalValue.isEmpty()) {
                if(LOG.isTraceEnabled()) LOG.trace("header name = {} header value is null", name);
                continue;
            }
            LOG.trace("Auditing request header {}", name);
            auditMap.put(name, config.isMask() ? Mask.maskRegex(optionalValue.get(), "requestHeader", name) : optionalValue.get());
        }
    }

    private static boolean isBodyField(String name) {
        return REQUEST_BODY_KEY.equals(name) || RESPONSE_BODY_KEY.equals(name);
    }

    private void auditRequestBody(LightLambdaExchange exchange, Map<String, Object> auditMap) {
        var request = exchange.getRequest();
        auditBody(auditMap, REQUEST_BODY_KEY, request.getBody(), request.getIsBase64Encoded(),
                request.getHeaders(), config.getRequestBodyMaxSize());
    }

    private void auditResponseBody(LightLambdaExchange exchange, Map<String, Object> auditMap) {
        var response = exchange.getFinalizedResponse(true);
        auditBody(auditMap, RESPONSE_BODY_KEY, response.getBody(), response.getIsBase64Encoded(),
                response.getHeaders(), config.getResponseBodyMaxSize());
    }

    private void auditBody(Map<String, Object> audit, String key, String body, Boolean encoded,
                           Map<String, String> headers, int limit) {
        if (body == null || body.isEmpty()) return;
        if (Boolean.TRUE.equals(encoded)) {
            audit.put(key, BASE64_BODY_OMITTED);
            return;
        }
        if (config.isMask()) {
            String type = Optional.ofNullable(headers)
                    .flatMap(h -> MapUtil.getValueIgnoreCase(h, HeaderKey.CONTENT_TYPE))
                    .orElse("").split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
            body = maskedBody(body, key, type);
            if (body == null) {
                audit.put(key, "[body omitted]");
                return;
            }
        }
        audit.put(key, body.substring(0, Math.min(body.length(), limit)));
    }

    private static boolean isMaskableScalar(Object value) {
        return value == null || value instanceof String || value instanceof Integer;
    }

    private static String maskedBody(String body, String key, String type) {
        try {
            if ("application/json".equals(type) || (type.contains("/") && type.endsWith("+json"))) {
                // Keep the same omission policy with Mask versions that silently skip unsupported values.
                var config = Configuration.defaultConfiguration().addEvaluationListeners(match -> {
                    var value = match.result();
                    boolean supported = value instanceof List<?> values
                            ? values.stream().allMatch(AuditMiddleware::isMaskableScalar)
                            : isMaskableScalar(value);
                    if (!supported) {
                        throw new IllegalArgumentException("Unsupported JSON mask target");
                    }
                    return EvaluationListener.EvaluationContinuation.CONTINUE;
                });
                String masked = Mask.maskJson(JsonPath.using(config).parse(body), key);
                // A missing or unmatched rule can return the original JSON with different whitespace.
                var mapper = Config.getInstance().getMapper();
                if (masked == null || masked.equals(body)
                        || Objects.equals(mapper.readTree(body), mapper.readTree(masked))) return null;
                return masked;
            }
            if (type.startsWith("text/") || "application/xml".equals(type)) {
                String masked = Mask.maskString(body, key);
                return body.equals(masked) ? null : masked;
            }
        } catch (Exception ignored) {
            // Parsing failures may contain the original payload. Never log their details.
        }
        return null;
    }

    // Audit query parameters
    private void auditQueryParameters(LightLambdaExchange exchange, Map<String, Object> auditMap) {
        Map<String, String> res = new HashMap<>();
        Map<String, String> queryParameters = exchange.getRequest().getQueryStringParameters();
        if (queryParameters != null && !queryParameters.isEmpty()) {
            for (String query : queryParameters.keySet()) {
                String value = queryParameters.get(query);
                String mask = config.isMask() ? Mask.maskRegex(value, QUERY_PARAMETERS_KEY, query) : value;
                res.put(query, mask);
            }
            auditMap.put(QUERY_PARAMETERS_KEY, res.toString());
        }
    }

    private void auditPathParameters(LightLambdaExchange exchange, Map<String, Object> auditMap) {
        Map<String, String> res = new HashMap<>();
        Map<String, String> pathParameters = exchange.getRequest().getPathParameters();
        if (pathParameters != null && !pathParameters.isEmpty()) {
            for (String name : pathParameters.keySet()) {
                String value = pathParameters.get(name);
                String mask = config.isMask() ? Mask.maskRegex(value, PATH_PARAMETERS_KEY, name) : value;
                res.put(name, mask);
            }
            auditMap.put(PATH_PARAMETERS_KEY, res.toString());
        }
    }

    private void auditServiceId(Map<String, Object> auditMap) {
        if (!StringUtils.isBlank(serviceId)) {
            auditMap.put(SERVICE_ID_KEY, serviceId);
        }
    }

    @Override
    public boolean isEnabled() {
        return config.isEnabled();
    }


}
