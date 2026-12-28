package com.networknt.aws.lambda.handler.middleware.validator;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.handler.middleware.header.HeaderMaps;
import com.networknt.aws.lambda.validator.ParameterType;
import com.networknt.aws.lambda.validator.RequestValidator;
import com.networknt.aws.lambda.validator.SchemaValidator;
import com.networknt.jsonoverlay.Overlay;
import com.networknt.oas.model.Parameter;
import com.networknt.oas.model.impl.ParameterImpl;
import com.networknt.oas.model.impl.SchemaImpl;
import com.networknt.openapi.NormalisedPath;
import com.networknt.openapi.OpenApiOperation;
import com.networknt.openapi.ValidatorConfig;
import com.networknt.status.Status;
import com.fasterxml.jackson.databind.node.TextNode;

import java.util.HashMap;
import java.util.List;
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
        var inherited = new HashMap<String, Parameter>();
        for (var parameter : operation.getPathObject().getParameters()) {
            if (ParameterType.is(parameter.getIn(), ParameterType.QUERY)) inherited.put(parameter.getName(), parameter);
        }
        for (var parameter : operation.getOperation().getParameters()) {
            if (ParameterType.is(parameter.getIn(), ParameterType.QUERY)) inherited.remove(parameter.getName());
        }
        if (!queries && !headers && inherited.isEmpty()) return super.validateRequest(path, event, operation);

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

        // The published validator only checks operation-level queries. Inherited queries
        // need their last value and required flag checked here as well.
        for (var parameter : inherited.values()) {
            String name = parameter.getName();
            String single = view.getQueryStringParameters() == null ? null : view.getQueryStringParameters().get(name);
            var values = queries ? multi.get(name) : null;
            if (values == null || values.isEmpty()) values = single == null ? List.of() : List.of(single);
            if (Boolean.TRUE.equals(parameter.getRequired()) && (single == null || single.isEmpty())) {
                return new Status("ERR11000", name, operation.getPathString().original());
            }
            status = validateValues(parameter, values, false);
            if (status != null) return status;
        }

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
                status = validateValues(parameter, valuesByName.get(parameter.getName()), true);
                if (status != null) return status;
            }
        }
        if (queries) {
            for (var parameter : operation.getOperation().getParameters()) {
                if (!ParameterType.is(parameter.getIn(), ParameterType.QUERY)) continue;
                status = validateValues(parameter, multi.get(parameter.getName()), true);
                if (status != null) return status;
            }
        }
        return null;
    }

    private Status validateValues(Parameter parameter, List<String> values, boolean lastChecked) {
        if (values == null || parameter.getSchema() == null) return null;
        int count = values.size() - (lastChecked ? 1 : 0);
        if (count <= 0) return null;
        var model = (SchemaImpl) parameter.getSchema();
        var schema = Overlay.toJson(model);
        if (schema == null || schema.isMissingNode() || schema.isNull()) {
            // The parameter source keeps the $ref, while the schema model resolves it.
            var resolved = Overlay.getParsedJson(model);
            if (resolved != null && resolved.isObject() && resolved.isEmpty()) return null;
            // Do not skip a nonempty schema whose constraints were lost in conversion.
            var source = Overlay.getParsedJson((ParameterImpl) parameter);
            if (source != null && (source.has("content")
                    || (source.path("schema").isObject() && source.path("schema").isEmpty()))) return null;
        }
        for (int i = 0; i < count; i++) {
            var value = new TextNode(Objects.toString(values.get(i), ""));
            var status = schemas.validate(value, schema, parameter.getName());
            if (status != null) return status;
        }
        return null;
    }
}
