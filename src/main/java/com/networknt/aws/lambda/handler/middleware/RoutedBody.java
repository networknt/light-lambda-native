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
        var multi = request.getMultiValueHeaders();
        boolean encoded = request.getHeaders().entrySet().stream().anyMatch(entry ->
                "Content-Encoding".equalsIgnoreCase(entry.getKey()) && unsupported(entry.getValue()));
        if (encoded || (multi != null && multi.entrySet().stream().anyMatch(entry ->
                "Content-Encoding".equalsIgnoreCase(entry.getKey()) && entry.getValue() != null
                        && entry.getValue().stream().anyMatch(RoutedBody::unsupported)))) {
            return new Status(415, "ERR_UNSUPPORTED_CONTENT_ENCODING", "UNSUPPORTED_CONTENT_ENCODING",
                    "Routed JSON requires an absent or identity Content-Encoding. Send uncompressed JSON.");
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

    /** DELETE proxy events retain their transport encoding outside sanitizer and validator checks. */
    public static boolean encodedProxyDelete(APIGatewayProxyRequestEvent request) {
        return "DELETE".equalsIgnoreCase(request.getHttpMethod()) && request.getBody() != null
                && Boolean.TRUE.equals(request.getIsBase64Encoded()) && !isRoutedJson(request) && isJson(request);
    }

    public static Status decodeForChecks(APIGatewayProxyRequestEvent request) {
        return encodedProxyDelete(request) ? decode(request) : decodeJson(request);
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
