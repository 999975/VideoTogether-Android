package org.videotogether.android;

import java.net.URI;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure Java HLS playlist URI rewriting, shared by the room relay and unit tests. */
final class HlsPlaylistUriResolver {
    private static final Pattern URI_ATTRIBUTE_PATTERN =
            Pattern.compile("(?i)([:,]\\s*URI\\s*=\\s*\\\")([^\\\"]*)(\\\")");

    private HlsPlaylistUriResolver() {}

    // java.net.URI.resolve drops the final path segment for query-only references
    // on some Android/JDK implementations. RFC 3986 requires retaining that path.
    private static String resolveReference(URI base, String value) {
        URI reference = URI.create(value);
        String rawPath = reference.getRawPath();
        if (!reference.isAbsolute() && reference.getRawAuthority() == null
                && (rawPath == null || rawPath.isEmpty())
                && (reference.getRawQuery() != null || reference.getRawFragment() != null)) {
            StringBuilder resolved = new StringBuilder();
            if (base.getScheme() != null) resolved.append(base.getScheme()).append(':');
            if (base.getRawAuthority() != null) resolved.append("//").append(base.getRawAuthority());
            if (base.getRawPath() != null) resolved.append(base.getRawPath());
            String query = reference.getRawQuery() != null
                    ? reference.getRawQuery() : base.getRawQuery();
            if (query != null) resolved.append('?').append(query);
            if (reference.getRawFragment() != null) resolved.append('#').append(reference.getRawFragment());
            return URI.create(resolved.toString()).toString();
        }
        return base.resolve(reference).toString();
    }

    static String resolveUriAttributes(String content, String baseUrl) {
        if (content == null || content.isEmpty() || baseUrl == null || baseUrl.isEmpty()) return content;
        Matcher matcher = URI_ATTRIBUTE_PATTERN.matcher(content);
        StringBuffer result = new StringBuffer();
        URI base;
        try {
            base = URI.create(baseUrl);
        } catch (IllegalArgumentException e) {
            return content;
        }
        while (matcher.find()) {
            String value = matcher.group(2);
            String resolved = value;
            try {
                resolved = resolveReference(base, value);
            } catch (IllegalArgumentException ignored) {
                // Keep malformed or non-standard URI attribute values unchanged.
            }
            matcher.appendReplacement(result, Matcher.quoteReplacement(
                    matcher.group(1) + resolved + matcher.group(3)));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    static String resolvePlaylistUris(String content, String baseUrl) {
        if (content == null || content.isEmpty() || baseUrl == null || baseUrl.isEmpty()) return content;
        final URI base;
        try {
            base = URI.create(baseUrl);
        } catch (IllegalArgumentException e) {
            return content;
        }
        StringBuilder result = new StringBuilder(content.length() + 128);
        String[] lines = content.split("(?<=\\n)", -1);
        for (String rawLine : lines) {
            int lineEnd = rawLine.length();
            while (lineEnd > 0 && (rawLine.charAt(lineEnd - 1) == '\n'
                    || rawLine.charAt(lineEnd - 1) == '\r')) lineEnd--;
            String line = rawLine.substring(0, lineEnd);
            int start = 0;
            while (start < line.length() && Character.isWhitespace(line.charAt(start))) start++;
            int end = line.length();
            while (end > start && Character.isWhitespace(line.charAt(end - 1))) end--;
            String value = line.substring(start, end);
            if (!value.isEmpty() && !value.startsWith("#")) {
                try {
                    value = resolveReference(base, value);
                    line = line.substring(0, start) + value + line.substring(end);
                } catch (IllegalArgumentException ignored) {
                    // Preserve malformed URI lines; Media3 will report the source error.
                }
            }
            result.append(line).append(rawLine.substring(lineEnd));
        }
        return result.toString();
    }
}
