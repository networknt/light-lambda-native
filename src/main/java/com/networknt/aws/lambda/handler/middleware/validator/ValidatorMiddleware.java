package com.networknt.aws.lambda.handler.middleware.validator;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.handler.MiddlewareHandler;
import com.networknt.aws.lambda.handler.middleware.RoutedBody;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.middleware.specification.OpenApiMiddleware;
import com.networknt.aws.lambda.validator.RequestValidator;
import com.networknt.aws.lambda.validator.SchemaValidator;
import com.networknt.openapi.ApiNormalisedPath;
import com.networknt.openapi.NormalisedPath;
import com.networknt.openapi.OpenApiOperation;
import com.networknt.openapi.ValidatorConfig;
import com.networknt.status.Status;
import com.networknt.utility.Constants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

import static com.networknt.aws.lambda.handler.middleware.audit.AuditMiddleware.AUDIT_ATTACHMENT_KEY;

public class ValidatorMiddleware implements MiddlewareHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ValidatorMiddleware.class);
    static final String STATUS_MISSING_OPENAPI_OPERATION = "ERR10012";

    RequestValidator requestValidator;

    private final ValidatorConfig config;

    public ValidatorMiddleware() {
        config = ValidatorConfig.load();
        final SchemaValidator schemaValidator = new SchemaValidator(OpenApiMiddleware.helper.openApi3);
        this.requestValidator = new RequestValidator(schemaValidator, config);
        LOG.info("ValidatorMiddleware is constructed");
    }

    @Override
    public Status execute(final LightLambdaExchange exchange) {
        LOG.trace("ValidatorMiddleware.execute starts.");
        String reqPath = exchange.getRequest().getPath();
        // if request path is in the skipPathPrefixes in the config, call the next handler directly to skip the validation.
        if (config.getSkipPathPrefixes() != null && config.getSkipPathPrefixes().stream().anyMatch(s -> reqPath.startsWith(s))) {
            LOG.debug("ValidatorMiddleware.execute ends with skipped path {}", reqPath);
            return successMiddlewareStatus();
        }
        final NormalisedPath requestPath = new ApiNormalisedPath(reqPath, OpenApiMiddleware.getBasePath());
        OpenApiOperation openApiOperation = null;
        Map<String, Object> auditInfo = (Map<String, Object>) exchange.getAttachment(AUDIT_ATTACHMENT_KEY);
        if(auditInfo != null) {
            openApiOperation = (OpenApiOperation)auditInfo.get(Constants.OPENAPI_OPERATION_STRING);
        }
        if(openApiOperation == null) {
            if (LOG.isDebugEnabled()) LOG.debug("ValidatorMiddleware.execute ends with an error.");
            return new Status(STATUS_MISSING_OPENAPI_OPERATION);
        }
        var request = exchange.getRequest();
        if (RoutedBody.encodedProxyJson(request)) request = request.clone();
        Status error = RoutedBody.decodeForChecks(request);
        if (error != null) return error;
        // Preserve the native missing-body error before validating parameters.
        if (!config.isSkipBodyValidation() && (request.getBody() == null
                || request.getBody().isEmpty())) {
            var body = openApiOperation.getOperation().getRequestBody();
            if (body != null && Boolean.TRUE.equals(body.getRequired())) {
                return new Status("ERR11014", openApiOperation.getMethod(), openApiOperation.getPathString().original());
            }
        }
        Status status = requestValidator.validateRequest(requestPath, queryView(request), openApiOperation);
        if(status != null) {
            if (LOG.isDebugEnabled()) LOG.debug("ValidatorHandler.handleRequest ends with an error.");
            return status;
        }
        return successMiddlewareStatus();
    }

    // RoutedQuery suppresses the single value whenever the multi-value key exists.
    // The shared validator already gives nonempty lists precedence.
    private static APIGatewayProxyRequestEvent queryView(APIGatewayProxyRequestEvent request) {
        var single = request.getQueryStringParameters();
        var multi = request.getMultiValueQueryStringParameters();
        if (single == null || single.isEmpty() || multi == null) return request;

        Map<String, String> filtered = null;
        for (var entry : multi.entrySet()) {
            var values = entry.getValue();
            if (values != null && !values.isEmpty()) continue;
            String name = entry.getKey();
            if (name == null || !single.containsKey(name)) continue;
            if (filtered == null) filtered = new LinkedHashMap<>(single);
            filtered.remove(name);
        }
        return filtered == null ? request : request.clone().withQueryStringParameters(filtered);
    }

    @Override
    public boolean isEnabled() {
        return config.isEnabled();
    }

}
