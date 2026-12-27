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
        if (ruleId.equals("sequence-second")) {
            Map<?, ?> current = (Map<?, ?>) input.get(headers);
            result.put(body, input.get(body) + "-" + (current == null ? "missing" : current.get("First")));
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
            case "reject" -> {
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
