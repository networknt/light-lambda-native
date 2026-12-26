package com.networknt.aws.lambda.handler.middleware.security;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

final class ClaimHeaders {
    private ClaimHeaders() {}

    static void apply(APIGatewayProxyRequestEvent request, Map<String, String> mappings,
                      Function<String, Object> claimValue) {
        if (mappings == null || mappings.isEmpty()) {
            return;
        }
        var headers = new HashMap<>(request.getHeaders());
        var multi = request.getMultiValueHeaders() == null ? null : new HashMap<>(request.getMultiValueHeaders());
        // A mapped name belongs to the verifier even when the token omits the claim.
        for (String name : mappings.values()) {
            headers.keySet().removeIf(name::equalsIgnoreCase);
            if (multi != null) {
                multi.keySet().removeIf(name::equalsIgnoreCase);
            }
        }
        mappings.forEach((claim, name) -> {
            Object value = claimValue.apply(claim);
            if (value != null) {
                headers.put(name, value.toString());
            }
        });
        request.setHeaders(headers);
        request.setMultiValueHeaders(multi);
    }
}
