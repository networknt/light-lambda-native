package com.networknt.aws.lambda.handler.middleware.validator;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.handler.middleware.header.HeaderMaps;
import com.networknt.aws.lambda.validator.ParameterType;
import com.networknt.aws.lambda.validator.RequestValidator;
import com.networknt.aws.lambda.validator.SchemaValidator;
import com.networknt.jsonoverlay.Overlay;
import com.networknt.oas.model.Parameter;
import com.networknt.oas.model.impl.SchemaImpl;
import com.networknt.openapi.NormalisedPath;
import com.networknt.openapi.OpenApiOperation;
import com.networknt.openapi.ValidatorConfig;
import com.networknt.status.Status;
import com.fasterxml.jackson.databind.node.TextNode;

import java.util.HashMap;
import java.util.Objects;
import java.util.TreeMap;

/** Apply the operation's query and header schemas to the values forwarded by the router. */
final class MultiValueRequestValidator extends RequestValidator {
    private final SchemaValidator schemas;

    MultiValueRequestValidator(SchemaValidator schemas, ValidatorConfig config) {
        super(schemas, config);
        this.schemas = schemas;
    }

    @Override
    public Status validateRequest(NormalisedPath path, APIGatewayProxyRequestEvent event, OpenApiOperation operation) {
        var multi = event.getMultiValueQueryStringParameters();
        boolean queries = multi != null && !multi.isEmpty();
        boolean headers = event.getMultiValueHeaders() != null && !event.getMultiValueHeaders().isEmpty();
        if (!queries && !headers) return super.validateRequest(path, event, operation);

        // The dependency validates one value per name. Give it the last forwarded value,
        // including multi-only parameters, without changing what other handlers see.
        var view = event.clone();
        if (queries) {
            var query = new HashMap<String, String>();
            if (event.getQueryStringParameters() != null) query.putAll(event.getQueryStringParameters());
            multi.forEach((name, values) -> {
                if (values == null || values.isEmpty()) query.remove(name);
                else query.put(name, Objects.toString(values.get(values.size() - 1), ""));
            });
            view.setQueryStringParameters(query);
        }
        var valuesByName = HeaderMaps.requestValues(event);
        if (headers) {
            var single = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
            valuesByName.forEach((name, values) -> {
                if (!values.isEmpty()) single.put(name, values.get(values.size() - 1));
            });
            view.setHeaders(single);
        }
        Status status = super.validateRequest(path, view, operation);
        if (status != null) return status;

        // Operation-level header declarations override inherited ones, regardless of casing.
        if (headers) {
            var declared = new TreeMap<String, Parameter>(String.CASE_INSENSITIVE_ORDER);
            for (var parameter : operation.getPathObject().getParameters()) {
                if (ParameterType.is(parameter.getIn(), ParameterType.HEADER)) declared.put(parameter.getName(), parameter);
            }
            for (var parameter : operation.getOperation().getParameters()) {
                if (ParameterType.is(parameter.getIn(), ParameterType.HEADER)) declared.put(parameter.getName(), parameter);
            }
            for (var parameter : declared.values()) {
                status = validateEarlier(parameter, valuesByName.get(parameter.getName()));
                if (status != null) return status;
            }
        }
        if (queries) {
            for (var parameter : operation.getOperation().getParameters()) {
                if (!ParameterType.is(parameter.getIn(), ParameterType.QUERY)) continue;
                status = validateEarlier(parameter, multi.get(parameter.getName()));
                if (status != null) return status;
            }
        }
        return null;
    }

    private Status validateEarlier(Parameter parameter, java.util.List<String> values) {
        if (values == null || values.size() < 2 || parameter.getSchema() == null) return null;
        var schema = Overlay.toJson((SchemaImpl) parameter.getSchema());
        for (int i = 0; i < values.size() - 1; i++) {
            var value = new TextNode(Objects.toString(values.get(i), ""));
            var status = schemas.validate(value, schema, parameter.getName());
            if (status != null) return status;
        }
        return null;
    }
}
