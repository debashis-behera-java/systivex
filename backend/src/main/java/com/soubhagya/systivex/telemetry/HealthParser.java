package com.soubhagya.systivex.telemetry;

import java.util.Set;

/**
 * Phase 6 deterministic parser for Spring Boot Actuator health bodies.
 *
 * <p>Pure and bounded: extracts only the top-level {@code status} string
 * and validates it against the statuses Actuator actually reports. The raw
 * body is never stored; only the validated status string becomes a twin
 * fact. Anything else (missing/blank/unexpected status, non-object body,
 * oversized body) throws {@link IllegalArgumentException} so the caller
 * records the service as health-unavailable with a limitation instead of
 * inferring health.
 *
 * <p>Dependency-free by design (no JSON library): the document is scanned
 * once, tracking object depth while skipping string contents, so a
 * {@code "status"} member nested under {@code components} can never be
 * mistaken for the service status. The value itself is still validated
 * against the known set — an unexpected shape fails closed rather than
 * guessing.
 */
public final class HealthParser {

    static final int MAX_CHARS = 65536;

    /** Health statuses Actuator reports; anything else is unexpected input. */
    private static final Set<String> KNOWN_STATUSES =
            Set.of("UP", "DOWN", "OUT_OF_SERVICE", "UNKNOWN");

    private HealthParser() {}

    /**
     * Returns the validated health status.
     *
     * @throws IllegalArgumentException when the body is missing, oversized,
     *     not a JSON object, or carries an unexpected status value
     */
    public static String parse(String body) {
        if (body == null || body.isBlank()) {
            throw new IllegalArgumentException("Health response is empty");
        }
        String trimmed = body.trim();
        if (trimmed.length() > MAX_CHARS) {
            throw new IllegalArgumentException("Health response exceeds size bound");
        }
        if (!trimmed.startsWith("{")) {
            throw new IllegalArgumentException("Health response is not a JSON object");
        }
        String value = topLevelStatus(trimmed);
        if (value == null) {
            throw new IllegalArgumentException("Health response carries no status field");
        }
        String status = value.trim();
        if (!KNOWN_STATUSES.contains(status)) {
            throw new IllegalArgumentException("Unexpected health status: " + status);
        }
        return status;
    }

    /**
     * Returns the raw value of the first {@code status} member at object
     * depth 1, or {@code null} when none exists. Nested component statuses
     * and status-looking text inside string values are deliberately skipped.
     */
    private static String topLevelStatus(String json) {
        int depth = 0;
        int i = 0;
        while (i < json.length()) {
            char c = json.charAt(i);
            if (c == '{') {
                depth++;
                i++;
            } else if (c == '}') {
                depth--;
                i++;
            } else if (c == '"') {
                int[] end = new int[1];
                String member = readString(json, i, end);
                if (member == null) {
                    return null;
                }
                i = end[0];
                if (depth == 1 && "status".equals(member)) {
                    int colon = skipWhitespace(json, i);
                    if (colon < json.length() && json.charAt(colon) == ':') {
                        int valueStart = skipWhitespace(json, colon + 1);
                        if (valueStart < json.length() && json.charAt(valueStart) == '"') {
                            return readString(json, valueStart, new int[1]);
                        }
                    }
                }
            } else {
                i++;
            }
        }
        return null;
    }

    private static int skipWhitespace(String json, int from) {
        int i = from;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        return i;
    }

    /**
     * Reads a quoted string, skipping escaped quotes so string bodies are
     * opaque. Returns {@code null} when input ends before a closing quote;
     * a partial token must never be treated as a valid value.
     */
    private static String readString(String json, int start, int[] end) {
        StringBuilder content = new StringBuilder();
        int i = start + 1;
        while (i < json.length()) {
            char c = json.charAt(i++);
            if (c == '"') {
                end[0] = i;
                return content.toString();
            }
            if (c == '\\' && i < json.length()) {
                content.append(c).append(json.charAt(i++));
            } else {
                content.append(c);
            }
        }
        end[0] = i;
        return null;
    }
}
