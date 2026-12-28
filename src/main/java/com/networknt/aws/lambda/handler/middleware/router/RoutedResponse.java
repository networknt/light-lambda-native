package com.networknt.aws.lambda.handler.middleware.router;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.LightLambdaExchange;

import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static java.util.Base64.getEncoder;

/** Convert HTTP bytes to an API Gateway proxy response without decoding opaque data. */
public final class RoutedResponse {
    private enum Payload { OPAQUE }
    private static final LightLambdaExchange.Attachable<Payload> PAYLOAD =
            LightLambdaExchange.Attachable.createAttachable(Payload.class);
    private static final Set<String> TRANSPORT_HEADERS = Set.of("content-length", "connection",
            "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailer",
            "transfer-encoding", "upgrade", "proxy-connection");

    private RoutedResponse() {}

    public static boolean hasOpaqueBody(LightLambdaExchange exchange) {
        return exchange.getAttachment(PAYLOAD) == Payload.OPAQUE;
    }

    static APIGatewayProxyResponseEvent convert(LightLambdaExchange exchange, HttpResponse<?> response) {
        byte[] bytes = (byte[]) response.body();
        var result = new APIGatewayProxyResponseEvent().withStatusCode(response.statusCode())
                .withHeaders(headers(response.headers())).withIsBase64Encoded(false);
        if (bytes.length == 0) return result.withBody("");
        if (isText(response.headers())) {
            try {
                return result.withBody(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
            } catch (CharacterCodingException invalidText) {
                // Preserve the original bytes instead of inserting replacement characters.
            }
        }
        exchange.addAttachment(PAYLOAD, Payload.OPAQUE);
        return result.withIsBase64Encoded(true).withBody(getEncoder().encodeToString(bytes));
    }

    private static boolean isText(HttpHeaders headers) {
        for (String field : headers.allValues("Content-Encoding")) {
            for (String coding : field.split(",")) {
                if (!coding.trim().equalsIgnoreCase("identity")) return false;
            }
        }
        String[] parts = headers.firstValue("Content-Type").orElse("").split(";");
        if (parts.length == 0) return false;
        // A Lambda text body is UTF-8. Use Base64 for other charsets to keep the declared encoding.
        for (int i = 1; i < parts.length; i++) {
            String[] parameter = parts[i].split("=", 2);
            if (parameter.length == 2 && parameter[0].trim().equalsIgnoreCase("charset")) {
                String charset = parameter[1].trim().replace("\"", "");
                if (!charset.equalsIgnoreCase("utf-8") && !charset.equalsIgnoreCase("utf8")) return false;
            }
        }
        String type = parts[0].trim().toLowerCase(Locale.ROOT);
        return type.startsWith("text/") || type.equals("application/json") || type.endsWith("+json")
                || type.equals("application/xml") || type.endsWith("+xml") || type.equals("application/javascript");
    }

    private static Map<String, String> headers(HttpHeaders headers) {
        var excluded = new HashSet<>(TRANSPORT_HEADERS);
        for (String field : headers.allValues("Connection")) {
            for (String name : field.split(",")) excluded.add(name.trim().toLowerCase(Locale.ROOT));
        }
        var result = new HashMap<String, String>();
        headers.map().forEach((name, values) -> {
            if (!excluded.contains(name.toLowerCase(Locale.ROOT)) && !values.isEmpty()) {
                result.put(name, name.equalsIgnoreCase("Content-Encoding") ? String.join(", ", values) : values.get(0));
            }
        });
        return result;
    }
}
