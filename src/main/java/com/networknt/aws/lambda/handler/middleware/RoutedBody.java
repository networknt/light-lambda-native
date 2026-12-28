package com.networknt.aws.lambda.handler.middleware;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.networknt.status.Status;
import com.networknt.utility.MapUtil;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;

public final class RoutedBody {
    private RoutedBody() {}

    private static boolean isRoutedJson(APIGatewayProxyRequestEvent request) {
        if (request.getBody() == null || request.getHeaders() == null
                || MapUtil.getValueIgnoreCase(request.getHeaders(), HeaderKey.SERVICE_ID).isEmpty()) {
            return false;
        }
        return isJson(request);
    }

    private static boolean isJson(APIGatewayProxyRequestEvent request) {
        if (request.getHeaders() == null) return true;
        String type = MapUtil.getValueIgnoreCase(request.getHeaders(), HeaderKey.CONTENT_TYPE)
                .orElse("application/json").split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return type.equals("application/json") || type.endsWith("+json");
    }

    private static boolean unsupported(String encoding) {
        if (encoding == null) return false;
        for (String value : encoding.split(",")) {
            if (!value.isBlank() && !value.trim().equalsIgnoreCase("identity")) return true;
        }
        return false;
    }

    /** Check the coding before any rule reads the body or service credentials are acquired. */
    public static Status checkEncoding(APIGatewayProxyRequestEvent request) {
        if (!isRoutedJson(request)) return null;
        return checkJsonEncoding(request);
    }

    private static Status checkJsonEncoding(APIGatewayProxyRequestEvent request) {
        var multi = request.getMultiValueHeaders();
        boolean encoded = request.getHeaders() != null && request.getHeaders().entrySet().stream().anyMatch(entry ->
                "Content-Encoding".equalsIgnoreCase(entry.getKey()) && unsupported(entry.getValue()));
        if (encoded || (multi != null && multi.entrySet().stream().anyMatch(entry ->
                "Content-Encoding".equalsIgnoreCase(entry.getKey()) && entry.getValue() != null
                        && entry.getValue().stream().anyMatch(RoutedBody::unsupported)))) {
            return new Status(415, "ERR_UNSUPPORTED_CONTENT_ENCODING", "UNSUPPORTED_CONTENT_ENCODING",
                    "JSON requires an absent or identity Content-Encoding. Send uncompressed JSON.");
        }
        return null;
    }

    /** Decode once for JSON checks. Leave non-JSON bytes for the HTTP router. */
    public static Status decodeJson(APIGatewayProxyRequestEvent request) {
        Status error = checkEncoding(request);
        if (error != null) return error;
        if (!Boolean.TRUE.equals(request.getIsBase64Encoded()) || !isRoutedJson(request)) return null;
        return decode(request);
    }

    /** JSON proxy events retain their transport encoding outside sanitizer and validator checks. */
    public static boolean encodedProxyJson(APIGatewayProxyRequestEvent request) {
        String method = request.getHttpMethod();
        return ("POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method)
                || "PATCH".equalsIgnoreCase(method) || "DELETE".equalsIgnoreCase(method))
                && request.getBody() != null
                && Boolean.TRUE.equals(request.getIsBase64Encoded()) && !isRoutedJson(request) && isJson(request);
    }

    public static Status decodeForChecks(APIGatewayProxyRequestEvent request) {
        if (!encodedProxyJson(request)) return decodeJson(request);
        Status error = checkJsonEncoding(request);
        return error == null ? decode(request) : error;
    }

    private static Status decode(APIGatewayProxyRequestEvent request) {
        try {
            byte[] bytes = Base64.getDecoder().decode(request.getBody());
            request.setBody(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
            request.setIsBase64Encoded(false);
            return null;
        } catch (IllegalArgumentException | CharacterCodingException invalidBody) {
            return new Status("ERR10015", "application/json");
        }
    }
}
