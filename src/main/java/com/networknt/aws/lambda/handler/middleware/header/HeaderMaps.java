package com.networknt.aws.lambda.handler.middleware.header;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Apply API Gateway header changes without disturbing unrelated repeated values. */
public final class HeaderMaps {
    private Map<String, String> single;
    private final Map<String, List<String>> multi;

    public HeaderMaps(Map<String, String> single, Map<String, List<String>> multi) {
        this.single = single;
        this.multi = multi;
    }

    public Map<String, String> single() { return single; }
    public Map<String, List<String>> multi() { return multi; }

    /** Both routing and validation must use the same values, even for mixed-case names. */
    public static Map<String, List<String>> requestValues(APIGatewayProxyRequestEvent request) {
        var result = new TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
        if (request.getMultiValueHeaders() != null) {
            request.getMultiValueHeaders().forEach((name, values) -> {
                var group = result.computeIfAbsent(name, ignored -> new ArrayList<>());
                if (values != null) {
                    for (String value : values) if (value != null) group.add(value);
                }
            });
        }
        if (request.getHeaders() != null) {
            request.getHeaders().forEach((name, value) -> {
                if (value != null) result.putIfAbsent(name, List.of(value));
            });
        }
        return result;
    }

    public static void set(APIGatewayProxyRequestEvent event, String name, String value) {
        var headers = write(event.getHeaders(), event.getMultiValueHeaders(), name, value);
        event.setHeaders(headers.single());
        event.setMultiValueHeaders(headers.multi());
    }

    public static void set(APIGatewayProxyResponseEvent event, String name, String value) {
        var headers = write(event.getHeaders(), event.getMultiValueHeaders(), name, value);
        event.setHeaders(headers.single());
        event.setMultiValueHeaders(headers.multi());
    }

    private static HeaderMaps write(Map<String, String> single, Map<String, List<String>> multi,
                                    String name, String value) {
        // Existing callers retain the single-value map across token, correlation and CORS writes.
        var headers = new HeaderMaps(single, multi == null ? null : new HashMap<>(multi));
        try {
            headers.set(name, value);
        } catch (UnsupportedOperationException immutableHeaders) {
            headers = copyOf(single, multi);
            headers.set(name, value);
        }
        return headers;
    }

    public static HeaderMaps copyOf(Map<String, String> single, Map<String, List<String>> multi) {
        // Event maps may be immutable. Repeated values are replaced, never edited in place.
        return new HeaderMaps(single == null ? null : new HashMap<>(single),
                multi == null ? null : new HashMap<>(multi));
    }

    public void remove(Collection<String> names) {
        if (names == null || names.isEmpty()) return;
        var removed = new HashSet<String>();
        names.forEach(name -> removed.add(name.toLowerCase(Locale.ROOT)));
        if (single != null) single.keySet().removeIf(name -> removed.contains(name.toLowerCase(Locale.ROOT)));
        if (multi != null) multi.keySet().removeIf(name -> removed.contains(name.toLowerCase(Locale.ROOT)));
    }

    public void apply(List<String> removals, Map<String, String> updates) {
        remove(removals);
        if (updates != null) updates.forEach(this::set);
    }

    private void set(String name, String value) {
        // Preserve an existing single-map spelling, but emit just one key in both maps.
        String key = name.toLowerCase(Locale.ROOT);
        String spelling = name;
        if (single != null) {
            for (String existing : single.keySet()) {
                if (existing.toLowerCase(Locale.ROOT).equals(key)) {
                    spelling = existing;
                    break;
                }
            }
        }
        remove(List.of(name));
        if (value == null) return;
        if (single == null && multi == null) single = new HashMap<>();
        if (single != null) single.put(spelling, value);
        if (multi != null) multi.put(spelling, List.of(value));
    }
}
