package com.networknt.aws.lambda.handler.middleware.validator;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.validator.ParameterType;
import com.networknt.aws.lambda.validator.RequestValidator;
import com.networknt.aws.lambda.validator.SchemaValidator;
import com.networknt.jsonoverlay.Overlay;
import com.networknt.oas.model.impl.SchemaImpl;
import com.networknt.openapi.NormalisedPath;
import com.networknt.openapi.OpenApiOperation;
import com.networknt.openapi.ValidatorConfig;
import com.networknt.status.Status;
import com.fasterxml.jackson.databind.node.TextNode;

import java.util.HashMap;
import java.util.Objects;

/** Apply the operation's query schemas to the values forwarded by the router. */
final class MultiValueRequestValidator extends RequestValidator {
    private final SchemaValidator schemas;

    MultiValueRequestValidator(SchemaValidator schemas, ValidatorConfig config) {
        super(schemas, config);
        this.schemas = schemas;
    }

    @Override
    public Status validateRequest(NormalisedPath path, APIGatewayProxyRequestEvent event, OpenApiOperation operation) {
        var multi = event.getMultiValueQueryStringParameters();
        if (multi == null || multi.isEmpty()) return super.validateRequest(path, event, operation);

        // The dependency validates one value per name. Give it the last forwarded value,
        // including multi-only parameters, without changing what other handlers see.
        var query = new HashMap<String, String>();
        if (event.getQueryStringParameters() != null) query.putAll(event.getQueryStringParameters());
        multi.forEach((name, values) -> {
            if (values == null || values.isEmpty()) query.remove(name);
            else query.put(name, Objects.toString(values.get(values.size() - 1), ""));
        });
        var view = event.clone().withQueryStringParameters(query);
        Status status = super.validateRequest(path, view, operation);
        if (status != null) return status;

        // Check earlier values with the same schema without revalidating the body or headers.
        for (var parameter : operation.getOperation().getParameters()) {
            if (!ParameterType.is(parameter.getIn(), ParameterType.QUERY)) continue;
            var values = multi.get(parameter.getName());
            if (values == null || values.size() < 2) continue;
            var schema = Overlay.toJson((SchemaImpl) parameter.getSchema());
            for (int i = 0; i < values.size() - 1; i++) {
                var value = new TextNode(Objects.toString(values.get(i), ""));
                status = schemas.validate(value, schema, parameter.getName());
                if (status != null) return status;
            }
        }
        return null;
    }
}
