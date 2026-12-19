package io.github.izuloom.korda.signalr.spring.internal;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * Strict browser origin parser and canonicalizer supporting exact {@code http}/{@code https} schemes,
 * ASCII DNS names, dotted-quad IPv4 literals, RFC 5952 canonical bracketed IPv6 literals, and effective ports.
 */
public final class OriginValidator {

    /** Prevents instantiation of this static origin validation helper. */
    private OriginValidator() {
    }

    /**
     * Validates nullability of the set and all elements first, then parses, canonicalizes, deduplicates-by-rejection,
     * and returns an immutable insertion-ordered copy of permitted browser origins.
     *
     * @param origins caller-supplied origin set
     * @return unmodifiable {@link LinkedHashSet} of canonical origin strings
     * @throws NullPointerException if {@code origins} or any element is {@code null}
     * @throws IllegalArgumentException if any origin is malformed or two entries are canonical duplicates
     */
    public static Set<String> canonicalizeAllowedOrigins(Set<String> origins) {
        Objects.requireNonNull(origins, "allowedOrigins");
        LinkedHashSet<String> snapshot = new LinkedHashSet<>(origins.size());
        for (String raw : origins) {
            Objects.requireNonNull(raw, "allowedOrigins element");
            snapshot.add(raw);
        }
        LinkedHashSet<String> canonical = new LinkedHashSet<>(snapshot.size());
        for (String raw : snapshot) {
            String normalized = normalizeOrigin(raw);
            if (!canonical.add(normalized)) {
                throw new IllegalArgumentException("Duplicate canonical origin in allowedOrigins");
            }
        }
        return Collections.unmodifiableSet(canonical);
    }

    /**
     * Parses and canonicalizes one browser origin, returning {@code null} if the input is malformed instead of
     * throwing so request-time origin checks can respond with HTTP 403 cleanly.
     *
     * @param rawOrigin raw {@code Origin} header value
     * @return canonical origin string, or {@code null} if invalid
     */
    public static String tryNormalizeOrigin(String rawOrigin) {
        if (rawOrigin == null) {
            return null;
        }
        try {
            return normalizeOrigin(rawOrigin);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /**
     * Parses and canonicalizes one exact {@code http} or {@code https} origin without userinfo, path, query,
     * fragment, wildcards, or non-ASCII characters.
     *
     * @param rawOrigin origin string to validate
     * @return canonical origin with lowercase scheme/host and default port omitted
     * @throws IllegalArgumentException if the origin syntax or port is invalid
     */
    public static String normalizeOrigin(String rawOrigin) {
        if (rawOrigin == null || rawOrigin.isEmpty()) {
            throw new IllegalArgumentException("Origin must not be empty");
        }
        int len = rawOrigin.length();
        for (int i = 0; i < len; i++) {
            char c = rawOrigin.charAt(i);
            if (c <= 0x20 || c >= 0x7F) {
                throw new IllegalArgumentException("Origin must contain only visible ASCII characters");
            }
            if (c == '*' || c == '@' || c == '?' || c == '#' || c == '\\') {
                throw new IllegalArgumentException("Origin contains forbidden characters");
            }
        }

        int schemeSep = rawOrigin.indexOf("://");
        if (schemeSep <= 0) {
            throw new IllegalArgumentException("Origin must include an http or https scheme");
        }
        String scheme = asciiLower(rawOrigin.substring(0, schemeSep));
        int defaultPort;
        if ("http".equals(scheme)) {
            defaultPort = 80;
        } else if ("https".equals(scheme)) {
            defaultPort = 443;
        } else {
            throw new IllegalArgumentException("Origin scheme must be http or https");
        }

        String authority = rawOrigin.substring(schemeSep + 3);
        if (authority.isEmpty() || authority.indexOf('/') >= 0) {
            throw new IllegalArgumentException("Origin must not contain a path or empty host");
        }

        String canonicalHost;
        int port = defaultPort;

        if (authority.charAt(0) == '[') {
            int closeBracket = authority.indexOf(']');
            if (closeBracket < 2) {
                throw new IllegalArgumentException("Malformed bracketed IPv6 host in origin");
            }
            String ipv6Raw = authority.substring(1, closeBracket);
            canonicalHost = "[" + canonicalizeIpv6(ipv6Raw) + "]";
            if (closeBracket + 1 < authority.length()) {
                if (authority.charAt(closeBracket + 1) != ':') {
                    throw new IllegalArgumentException("Unexpected characters after IPv6 host in origin");
                }
                port = parsePort(authority.substring(closeBracket + 2));
            }
        } else {
            if (authority.indexOf('[') >= 0 || authority.indexOf(']') >= 0) {
                throw new IllegalArgumentException("Unexpected bracket in origin host");
            }
            int colon = authority.indexOf(':');
            String hostPart;
            if (colon >= 0) {
                if (authority.indexOf(':', colon + 1) >= 0) {
                    throw new IllegalArgumentException("Unbracketed IPv6 literal or duplicate colon in origin");
                }
                hostPart = authority.substring(0, colon);
                port = parsePort(authority.substring(colon + 1));
            } else {
                hostPart = authority;
            }
            canonicalHost = canonicalizeHostOrIpv4(hostPart);
        }

        if (port == defaultPort) {
            return scheme + "://" + canonicalHost;
        }
        return scheme + "://" + canonicalHost + ":" + port;
    }

    /**
     * Parses a strict decimal port in {@code 1..65535} with no sign or leading zeros.
     *
     * @param portText port substring after colon
     * @return validated port number
     * @throws IllegalArgumentException if the port is empty, non-numeric, has leading zeros, or is out of range
     */
    private static int parsePort(String portText) {
        if (portText.isEmpty() || portText.length() > 5 || portText.charAt(0) == '0') {
            throw new IllegalArgumentException("Invalid origin port");
        }
        int value = 0;
        for (int i = 0; i < portText.length(); i++) {
            char c = portText.charAt(i);
            if (c < '0' || c > '9') {
                throw new IllegalArgumentException("Non-digit character in origin port");
            }
            value = value * 10 + (c - '0');
        }
        if (value < 1 || value > 65_535) {
            throw new IllegalArgumentException("Origin port out of range 1..65535");
        }
        return value;
    }

    /**
     * Validates and lowercases an ASCII DNS hostname or strict dotted-quad IPv4 literal.
     *
     * @param rawHost host component without brackets or port
     * @return canonical lowercase host or IPv4 string
     * @throws IllegalArgumentException if the host is neither a valid IPv4 literal nor a valid ASCII DNS name
     */
    private static String canonicalizeHostOrIpv4(String rawHost) {
        if (rawHost.isEmpty() || rawHost.length() > 253) {
            throw new IllegalArgumentException("Origin host length is invalid");
        }
        if (rawHost.charAt(0) == '.' || rawHost.charAt(rawHost.length() - 1) == '.') {
            throw new IllegalArgumentException("Origin host must not begin or end with a dot");
        }

        String[] labels = splitDot(rawHost);
        String lastLabel = labels[labels.length - 1];
        if (isAllDigits(lastLabel)) {
            return validateStrictIpv4(labels);
        }

        StringBuilder sb = new StringBuilder(rawHost.length());
        for (int i = 0; i < labels.length; i++) {
            String label = labels[i];
            if (label.isEmpty() || label.length() > 63) {
                throw new IllegalArgumentException("Invalid DNS label length in origin");
            }
            if (label.charAt(0) == '-' || label.charAt(label.length() - 1) == '-') {
                throw new IllegalArgumentException("DNS label must not start or end with a hyphen");
            }
            if (i > 0) {
                sb.append('.');
            }
            for (int j = 0; j < label.length(); j++) {
                char c = label.charAt(j);
                if (c >= 'A' && c <= 'Z') {
                    sb.append((char) (c + ('a' - 'A')));
                } else if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-') {
                    sb.append(c);
                } else {
                    throw new IllegalArgumentException("Invalid character in ASCII DNS hostname");
                }
            }
        }
        return sb.toString();
    }

    /**
     * Validates a strict dotted-quad IPv4 address with four decimal octets {@code 0..255} and no leading zeros.
     *
     * @param labels dot-separated segments
     * @return canonical dotted-quad IPv4 string
     * @throws IllegalArgumentException if the input is not a strict four-octet IPv4 literal
     */
    private static String validateStrictIpv4(String[] labels) {
        if (labels.length != 4) {
            throw new IllegalArgumentException("Invalid IPv4 literal in origin");
        }
        StringBuilder sb = new StringBuilder(15);
        for (int i = 0; i < 4; i++) {
            String part = labels[i];
            if (part.isEmpty() || part.length() > 3 || (part.length() > 1 && part.charAt(0) == '0')) {
                throw new IllegalArgumentException("Invalid IPv4 octet in origin");
            }
            int octet = 0;
            for (int j = 0; j < part.length(); j++) {
                char c = part.charAt(j);
                if (c < '0' || c > '9') {
                    throw new IllegalArgumentException("Invalid IPv4 octet digit in origin");
                }
                octet = octet * 10 + (c - '0');
            }
            if (octet > 255) {
                throw new IllegalArgumentException("IPv4 octet out of range 0..255");
            }
            if (i > 0) {
                sb.append('.');
            }
            sb.append(octet);
        }
        return sb.toString();
    }

    /**
     * Parses a strict RFC 4291 IPv6 literal (with optional embedded dotted-quad IPv4 tail, no zone identifier)
     * and formats it in RFC 5952 lowercase canonical form.
     *
     * @param raw IPv6 literal without surrounding square brackets
     * @return canonical RFC 5952 lowercase IPv6 text
     * @throws IllegalArgumentException if the IPv6 literal is malformed
     */
    private static String canonicalizeIpv6(String raw) {
        if (raw.isEmpty() || raw.indexOf('%') >= 0) {
            throw new IllegalArgumentException("Invalid IPv6 literal in origin");
        }
        int[] groups = parseIpv6Groups(raw);
        return formatRfc5952(groups);
    }

    /**
     * Parses an IPv6 text address into eight 16-bit unsigned group values.
     *
     * @param raw IPv6 text without brackets
     * @return array of eight integers in {@code 0..65535}
     * @throws IllegalArgumentException if the IPv6 grammar is violated
     */
    private static int[] parseIpv6Groups(String raw) {
        int doubleColon = raw.indexOf("::");
        if (doubleColon >= 0 && raw.indexOf("::", doubleColon + 2) >= 0) {
            throw new IllegalArgumentException("Multiple '::' compressions in IPv6 literal");
        }

        int[] head;
        int[] tail;
        if (doubleColon >= 0) {
            String left = raw.substring(0, doubleColon);
            String right = raw.substring(doubleColon + 2);
            if (!left.isEmpty() && (left.startsWith(":") || left.endsWith(":"))) {
                throw new IllegalArgumentException("Malformed IPv6 prefix before '::'");
            }
            if (!right.isEmpty() && (right.startsWith(":") || right.endsWith(":"))) {
                throw new IllegalArgumentException("Malformed IPv6 suffix after '::'");
            }
            head = left.isEmpty() ? new int[0] : parseIpv6SegmentList(left, false);
            tail = right.isEmpty() ? new int[0] : parseIpv6SegmentList(right, true);
            if (head.length + tail.length >= 8) {
                throw new IllegalArgumentException("Invalid '::' compression length in IPv6 literal");
            }
            int[] result = new int[8];
            System.arraycopy(head, 0, result, 0, head.length);
            System.arraycopy(tail, 0, result, 8 - tail.length, tail.length);
            return result;
        }

        if (raw.startsWith(":") || raw.endsWith(":")) {
            throw new IllegalArgumentException("Leading or trailing colon in IPv6 literal");
        }
        int[] all = parseIpv6SegmentList(raw, true);
        if (all.length != 8) {
            throw new IllegalArgumentException("Expected 8 groups in uncompressed IPv6 literal");
        }
        return all;
    }

    /**
     * Parses a colon-separated list of 16-bit hex groups and optional trailing dotted-quad IPv4 address.
     *
     * @param part colon-separated segment list
     * @param allowIpv4Tail whether the last segment may be a dotted-quad IPv4 literal
     * @return parsed 16-bit group values
     * @throws IllegalArgumentException if any segment is malformed
     */
    private static int[] parseIpv6SegmentList(String part, boolean allowIpv4Tail) {
        String[] tokens = splitColon(part);
        int count = tokens.length;
        boolean hasIpv4Tail = allowIpv4Tail && tokens[count - 1].indexOf('.') >= 0;
        int outLen = hasIpv4Tail ? count + 1 : count;
        int[] out = new int[outLen];
        int hexLimit = hasIpv4Tail ? count - 1 : count;
        for (int i = 0; i < hexLimit; i++) {
            out[i] = parseHexGroup(tokens[i]);
        }
        if (hasIpv4Tail) {
            String[] ipv4Labels = splitDot(tokens[count - 1]);
            validateStrictIpv4(ipv4Labels);
            int a = Integer.parseInt(ipv4Labels[0]);
            int b = Integer.parseInt(ipv4Labels[1]);
            int c = Integer.parseInt(ipv4Labels[2]);
            int d = Integer.parseInt(ipv4Labels[3]);
            out[hexLimit] = (a << 8) | b;
            out[hexLimit + 1] = (c << 8) | d;
        }
        return out;
    }

    /**
     * Parses one 1..4 digit hexadecimal IPv6 16-bit group.
     *
     * @param token hex segment
     * @return integer in {@code 0..65535}
     * @throws IllegalArgumentException if the segment is empty, longer than 4 chars, or non-hex
     */
    private static int parseHexGroup(String token) {
        if (token.isEmpty() || token.length() > 4) {
            throw new IllegalArgumentException("Invalid IPv6 hex group length");
        }
        int value = 0;
        for (int i = 0; i < token.length(); i++) {
            int digit = hexValue(token.charAt(i));
            if (digit < 0) {
                throw new IllegalArgumentException("Invalid hex digit in IPv6 literal");
            }
            value = (value << 4) | digit;
        }
        return value;
    }

    /**
     * Formats eight 16-bit IPv6 groups according to RFC 5952 (lowercase hex, no leading zeros, compressing
     * the leftmost longest run of at least two zero groups).
     *
     * @param groups eight 16-bit unsigned groups
     * @return canonical RFC 5952 string
     */
    private static String formatRfc5952(int[] groups) {
        int bestStart = -1;
        int bestLen = 1;
        int curStart = -1;
        int curLen = 0;
        for (int i = 0; i < 8; i++) {
            if (groups[i] == 0) {
                if (curStart < 0) {
                    curStart = i;
                    curLen = 1;
                } else {
                    curLen++;
                }
                if (curLen > bestLen) {
                    bestStart = curStart;
                    bestLen = curLen;
                }
            } else {
                curStart = -1;
                curLen = 0;
            }
        }

        StringBuilder sb = new StringBuilder(39);
        int i = 0;
        while (i < 8) {
            if (i == bestStart) {
                sb.append("::");
                i += bestLen;
                continue;
            }
            if (i > 0 && i != bestStart + bestLen) {
                sb.append(':');
            }
            sb.append(Integer.toHexString(groups[i]));
            i++;
        }
        return sb.toString();
    }

    /**
     * Splits a non-empty string strictly on {@code '.'}, preserving empty segments.
     *
     * @param input input string
     * @return dot-delimited parts
     */
    private static String[] splitDot(String input) {
        return splitChar(input, '.');
    }

    /**
     * Splits a non-empty string strictly on {@code ':'}, preserving empty segments.
     *
     * @param input input string
     * @return colon-delimited parts
     */
    private static String[] splitColon(String input) {
        return splitChar(input, ':');
    }

    /**
     * Splits a string on a single ASCII delimiter without regex overhead, preserving empty segments.
     *
     * @param input input string
     * @param delim delimiter character
     * @return array of substrings
     */
    private static String[] splitChar(String input, char delim) {
        int count = 1;
        for (int i = 0; i < input.length(); i++) {
            if (input.charAt(i) == delim) {
                count++;
            }
        }
        String[] result = new String[count];
        int start = 0;
        int idx = 0;
        for (int i = 0; i < input.length(); i++) {
            if (input.charAt(i) == delim) {
                result[idx++] = input.substring(start, i);
                start = i + 1;
            }
        }
        result[idx] = input.substring(start);
        return result;
    }

    /**
     * Returns whether {@code text} is non-empty and consists exclusively of ASCII decimal digits {@code '0'..'9'}.
     *
     * @param text string to check
     * @return {@code true} if all characters are ASCII digits
     */
    private static boolean isAllDigits(String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    /**
     * Converts an ASCII hexadecimal digit to its integer value {@code 0..15}, or {@code -1} if invalid.
     *
     * @param c character to decode
     * @return integer value or {@code -1}
     */
    private static int hexValue(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return 10 + (c - 'a');
        }
        if (c >= 'A' && c <= 'F') {
            return 10 + (c - 'A');
        }
        return -1;
    }

    /**
     * Lowercases ASCII uppercase letters {@code 'A'..'Z'} without locale dependence.
     *
     * @param text input string
     * @return ASCII-lowercased string
     */
    public static String asciiLower(String text) {
        int len = text.length();
        StringBuilder sb = null;
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                if (sb == null) {
                    sb = new StringBuilder(len);
                    sb.append(text, 0, i);
                }
                sb.append((char) (c + ('a' - 'A')));
            } else if (sb != null) {
                sb.append(c);
            }
        }
        return sb == null ? text : sb.toString();
    }
}
