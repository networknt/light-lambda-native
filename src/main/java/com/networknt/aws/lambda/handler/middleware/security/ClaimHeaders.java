package com.networknt.aws.lambda.handler.middleware.security;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.security.SecurityConfig;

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
        // A mapped name belongs to the verifier even when the token omits the claim.
        clear(request, mappings);
        var headers = request.getHeaders();
        mappings.forEach((claim, name) -> {
            Object value = claimValue.apply(claim);
            if (value != null) {
                headers.put(name, value.toString());
            }
        });
    }

    /** SWT needs its inputs until verification finishes, even when a claim will replace one of them. */
    static void clearExceptSwtCredentials(APIGatewayProxyRequestEvent request, SecurityConfig config) {
        clear(request, config.getPassThroughClaims(),
                SecurityHeaders.swtClientIdHeader(config), SecurityHeaders.swtClientSecretHeader(config));
    }

    static void clear(APIGatewayProxyRequestEvent request, Map<String, String> mappings) {
        clear(request, mappings, null, null);
    }

    /** Remove client-sent copies of the mapped headers. The event can hold immutable maps, so replace them. */
    private static void clear(APIGatewayProxyRequestEvent request, Map<String, String> mappings,
                              String clientHeader, String secretHeader) {
        if (mappings == null || mappings.isEmpty()) {
            return;
        }
        var headers = request.getHeaders() == null ? new HashMap<String, String>() : new HashMap<>(request.getHeaders());
        var multi = request.getMultiValueHeaders() == null ? null : new HashMap<>(request.getMultiValueHeaders());
        for (String name : mappings.values()) {
            if (name != null && (name.equalsIgnoreCase(clientHeader) || name.equalsIgnoreCase(secretHeader))) continue;
            headers.keySet().removeIf(header -> header.equalsIgnoreCase(name));
            if (multi != null) {
                multi.keySet().removeIf(header -> header.equalsIgnoreCase(name));
            }
        }
        request.setHeaders(headers);
        request.setMultiValueHeaders(multi);
    }
}
