package com.networknt.aws.lambda.handler.middleware.header;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/** Apply API Gateway header changes without disturbing unrelated repeated values. */
public record HeaderMaps(Map<String, String> single, Map<String, List<String>> multi) {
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
        if (updates == null || updates.isEmpty()) return;
        if (single != null) update(single, updates, Function.identity());
        if (multi != null) update(multi, updates, Collections::singletonList);
    }

    private static <T> void update(Map<String, T> headers, Map<String, String> updates, Function<String, T> value) {
        // Preserve the spelling of existing keys, including differently cased duplicates.
        var byName = new HashMap<String, String>();
        updates.forEach((name, replacement) -> byName.put(name.toLowerCase(Locale.ROOT), replacement));
        var existing = new HashSet<String>();
        headers.replaceAll((name, current) -> {
            String key = name.toLowerCase(Locale.ROOT);
            existing.add(key);
            return byName.containsKey(key) ? value.apply(byName.get(key)) : current;
        });
        updates.forEach((name, replacement) -> {
            String key = name.toLowerCase(Locale.ROOT);
            if (existing.add(key)) headers.put(name, value.apply(byName.get(key)));
        });
    }
}
