package com.networknt.aws.lambda.middleware.transformer;

import com.networknt.rule.IAction;
import com.networknt.rule.RuleActionValue;
import com.networknt.rule.RuleConstants;
import com.networknt.status.Status;

import java.util.Collection;
import java.util.List;
import java.util.Map;

public class SequenceAction implements IAction {
    @Override
    public void performAction(String ruleId, String actionId, Map<String, Object> input,
                              Map<String, Object> result, Collection<RuleActionValue> values) {
        String phase = input.containsKey("statusCode") ? "response" : "request";
        String body = phase + "Body";
        String headers = phase + "Headers";
        result.put(RuleConstants.RESULT, true);
        if (input.containsKey("responseBodyBase64")) {
            if (input.containsKey(body)) throw new AssertionError("Opaque bytes exposed as text");
            Map<?, ?> current = (Map<?, ?>) input.get(headers);
            switch (String.valueOf(current.get("content-type"))) {
                case "application/pdf" -> result.put(body, "replacement");
                case "image/png" -> {
                    result.put("acceptOpaqueResponse", true);
                    result.put(headers, Map.of("update", Map.of("X-Checked", "yes")));
                }
                case "text/plain" -> { } // A text-only rule that did not inspect the opaque body.
                default -> {
                    result.put("validationError", true);
                    result.put("errorMessage", "denied");
                    result.put("statusCode", 403);
                }
            }
            return;
        }
        if (ruleId.equals("sequence-second")) {
            Map<?, ?> current = (Map<?, ?>) input.get(headers);
            result.put(body, input.get(body) + "-" + (current == null ? "missing" : current.get("First")));
            return;
        }
        if (input.get(body) instanceof String value && value.startsWith("{")) {
            result.put("validationError", true);
            result.put("errorMessage", value);
            return;
        }
        switch ((String) input.get(body)) {
            case "remove" -> result.put(headers, Map.of("remove", List.of("old")));
            case "mixed-query" -> {
                // A rule may edit and return the map it received.
                Map<String, Object> query = (Map<String, Object>) input.get("queryParameters");
                query.put("limit", "2");
                query.remove("drop");
                query.put("ids", List.of(1, 2, 2));
                result.put("queryString", com.networknt.config.JsonMapper.toJson(query));
            }
            case "query" -> result.put("queryString", "{\"limit\":2,\"new\":\"value\"}");
            case "existing" -> {
                Map<?, ?> current = (Map<?, ?>) input.get(headers);
                result.put(headers, Map.of("remove", List.of("old"), "update", Map.of("First", current.get("Source"))));
            }
            case "raw", "text", "missing", "redirect", "invalid" -> {
                result.put("validationError", true);
                result.put("errorMessage", "text".equals(input.get(body)) ? "not allowed" : "{\"error\":\"invalid context\"}");
                result.put("contentType", "text".equals(input.get(body)) ? "text/plain" : "application/json");
                switch ((String) input.get(body)) {
                    case "raw" -> result.put("statusCode", 401);
                    case "text" -> result.put("statusCode", 403);
                    case "redirect" -> result.put("statusCode", 302);
                    case "invalid" -> result.put("statusCode", 600);
                }
            }
            case "text-reply" -> {
                result.put("responseBody", "ok");
                result.put("contentType", "text/plain");
            }
            case "default-type" -> {
                result.put("validationError", true);
                result.put("errorMessage", "{}");
                result.put("statusCode", 422);
            }
            case "reject", "both-formats" -> {
                if ("both-formats".equals(input.get(body))) {
                    result.put("statusCode", 403);
                    result.put("contentType", "text/plain");
                }
                result.put("validationError", true);
                result.put("errorMessage", new Status("ERR10001").toString());
            }
            case "throw" -> throw new IllegalStateException("internal rule details");
            case "reply" -> {
                result.put("responseBody", "accepted");
                result.put("statusCode", 202);
            }
            default -> {
                result.put(body, "changed");
                result.put(headers, Map.of("remove", List.of("old"), "update", Map.of("First", "one")));
            }
        }
    }
}
