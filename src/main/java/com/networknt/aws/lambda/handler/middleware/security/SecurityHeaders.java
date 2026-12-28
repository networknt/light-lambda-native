package com.networknt.aws.lambda.handler.middleware.security;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.status.Status;

/** A security handler reads one value. Only that same value may reach dispatch. */
final class SecurityHeaders {
    private SecurityHeaders() {}

    static Status check(APIGatewayProxyRequestEvent request, String... names) {
        for (String name : names) {
            if (name == null || name.isBlank()) continue;
            String single = null;
            if (request.getHeaders() != null) {
                for (var entry : request.getHeaders().entrySet()) {
                    if (!name.equalsIgnoreCase(entry.getKey())) continue;
                    if (single != null || entry.getValue() == null) return ambiguous();
                    single = entry.getValue();
                }
            }
            if (request.getMultiValueHeaders() == null) continue;
            boolean seen = false;
            for (var entry : request.getMultiValueHeaders().entrySet()) {
                if (!name.equalsIgnoreCase(entry.getKey())) continue;
                var values = entry.getValue();
                if (seen || single == null || values == null || values.size() != 1
                        || !single.equals(values.get(0))) return ambiguous();
                seen = true;
            }
        }
        return null;
    }

    private static Status ambiguous() {
        return new Status(400, "ERR_AMBIGUOUS_SECURITY_HEADER", "AMBIGUOUS_SECURITY_HEADER",
                "Supply each security header once with consistent values.");
    }
}
