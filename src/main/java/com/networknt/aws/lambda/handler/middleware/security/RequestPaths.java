package com.networknt.aws.lambda.handler.middleware.security;

import com.networknt.status.Status;

import java.util.regex.Pattern;

/** Path checks for authentication rules. Keep the matching rules consistent with light-4j unified security. */
final class RequestPaths {
    private static final String AMBIGUOUS_REQUEST_PATH = "ERR10099";

    // The path can arrive raw or decoded, so accept any level of percent-encoding.
    private static final Pattern SEPARATOR = Pattern.compile("[/\\\\]|%(?:25)*(?:2f|5c)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PARAMETER = Pattern.compile(";|%(?:25)*3b", Pattern.CASE_INSENSITIVE);
    private static final Pattern ENCODED_DOT = Pattern.compile("%(?:25)*2e", Pattern.CASE_INSENSITIVE);

    private RequestPaths() {}

    /** Detect "." and ".." segments, including encoded forms and segments with path parameters such as "..;a=b". */
    static boolean hasDotSegment(String path) {
        if (path == null || (path.indexOf('.') < 0 && path.indexOf('%') < 0)) return false;
        for (String segment : SEPARATOR.split(path)) {
            String name = ENCODED_DOT.matcher(PARAMETER.split(segment, 2)[0]).replaceAll(".");
            if (name.equals(".") || name.equals("..")) return true;
        }
        return false;
    }

    static Status ambiguousPathStatus() {
        // Spell out the status because an older light-4j status.yml doesn't define this code.
        return new Status(400, AMBIGUOUS_REQUEST_PATH, "AMBIGUOUS_REQUEST_PATH",
                "The request path must not contain dot segments.");
    }

    /** Match whole segments. A prefix with a trailing slash already supplies the boundary. */
    static boolean matchesSegments(String path, String prefix) {
        return prefix != null && !prefix.isEmpty() && path.startsWith(prefix)
                && (path.length() == prefix.length() || prefix.endsWith("/") || path.charAt(prefix.length()) == '/');
    }
}
