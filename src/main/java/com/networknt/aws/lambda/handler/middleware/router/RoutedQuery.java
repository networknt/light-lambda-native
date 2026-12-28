package com.networknt.aws.lambda.handler.middleware.router;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.StringJoiner;

final class RoutedQuery {
    private RoutedQuery() {}

    static String appendTo(String url, APIGatewayProxyRequestEvent request) {
        var query = new StringJoiner("&");
        var multi = request.getMultiValueQueryStringParameters();
        if (multi != null) {
            multi.forEach((name, values) -> {
                if (values != null) {
                    for (String value : values) add(query, name, value);
                }
            });
        }
        var single = request.getQueryStringParameters();
        var path = request.getPathParameters();
        if (single != null) {
            single.forEach((name, value) -> {
                // Handler also copies route parameters into the single-value query map.
                if (multi != null && multi.containsKey(name)) return;
                if (path != null && path.containsKey(name) && java.util.Objects.equals(path.get(name), value)) return;
                add(query, name, value);
            });
        }
        if (query.length() == 0) return url;
        return url + (url.contains("?") ? "&" : "?") + query;
    }

    private static void add(StringJoiner query, String name, String value) {
        if (name != null) query.add(encode(name) + "=" + (value == null ? "" : encode(value)));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
