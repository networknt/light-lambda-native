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

    /** Decode once for JSON checks. Leave non-JSON bytes for the HTTP router. */
    public static Status decodeJson(APIGatewayProxyRequestEvent request) {
        if (!Boolean.TRUE.equals(request.getIsBase64Encoded()) || request.getBody() == null
                || request.getHeaders() == null
                || MapUtil.getValueIgnoreCase(request.getHeaders(), HeaderKey.SERVICE_ID).isEmpty()) {
            return null;
        }
        String type = MapUtil.getValueIgnoreCase(request.getHeaders(), HeaderKey.CONTENT_TYPE)
                .orElse("application/json").split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        if (!type.equals("application/json") && !type.endsWith("+json")) return null;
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
