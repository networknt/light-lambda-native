package com.networknt.aws.lambda.handler.middleware.security;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.security.SecurityConfig;
import com.networknt.status.Status;

import java.util.HashMap;
import java.util.Map;

/** A security handler reads one value. Only that same value may reach dispatch. */
final class SecurityHeaders {
    private SecurityHeaders() {}

    // A partial security.yml can omit either default supplied by the bundled configuration.
    static String swtClientIdHeader(SecurityConfig config) {
        String name = config.getSwtClientIdHeader();
        return name == null || name.isBlank() ? "swt-client" : name;
    }

    static String swtClientSecretHeader(SecurityConfig config) {
        String name = config.getSwtClientSecretHeader();
        return name == null || name.isBlank() ? "swt-secret" : name;
    }

    static void clearSwtCredentials(APIGatewayProxyRequestEvent request, SecurityConfig config) {
        String client = swtClientIdHeader(config);
        String secret = swtClientSecretHeader(config);
        request.setHeaders(withoutCredentials(request.getHeaders(), client, secret));
        request.setMultiValueHeaders(withoutCredentials(request.getMultiValueHeaders(), client, secret));
    }

    // API Gateway maps can be immutable. Copy only when a credential is present.
    private static <T> Map<String, T> withoutCredentials(Map<String, T> headers, String client, String secret) {
        if (headers == null) return null;
        Map<String, T> result = headers;
        for (String name : headers.keySet()) {
            if (client.equalsIgnoreCase(name) || secret.equalsIgnoreCase(name)) {
                if (result == headers) result = new HashMap<>(headers);
                result.remove(name);
            }
        }
        return result;
    }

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
