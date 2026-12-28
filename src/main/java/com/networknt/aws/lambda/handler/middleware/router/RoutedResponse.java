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
import java.util.List;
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
                .withIsBase64Encoded(false);
        headers(response.headers(), result);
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
                if (!coding.isBlank() && !coding.trim().equalsIgnoreCase("identity")) return false;
            }
        }
        // Media types can be missing or unfamiliar. Strict UTF-8 decoding in convert()
        // determines whether the bytes can round-trip through an API Gateway text body.
        return true;
    }

    private static void headers(HttpHeaders headers, APIGatewayProxyResponseEvent response) {
        var excluded = new HashSet<>(TRANSPORT_HEADERS);
        for (String field : headers.allValues("Connection")) {
            for (String name : field.split(",")) excluded.add(name.trim().toLowerCase(Locale.ROOT));
        }
        var single = new HashMap<String, String>();
        var multi = new HashMap<String, List<String>>();
        headers.map().forEach((name, values) -> {
            if (!excluded.contains(name.toLowerCase(Locale.ROOT)) && !values.isEmpty()) {
                // Gateway merges identical name/value pairs across the two maps.
                single.put(name, values.get(0));
                multi.put(name, List.copyOf(values));
            }
        });
        response.setHeaders(single);
        response.setMultiValueHeaders(multi);
    }
}
