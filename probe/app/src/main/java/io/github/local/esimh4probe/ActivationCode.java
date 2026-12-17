package io.github.local.esimh4probe;

/** SGP.22 activation codes ("LPA:1$address$matchingId…"). No Android imports, for the unit tests. */
final class ActivationCode {
    private static final int MAX_ADDRESS_LENGTH = 128;

    private ActivationCode() {}

    static boolean isActivationCode(String text) {
        if (text == null) return false;
        String trimmed = text.trim();
        return trimmed.regionMatches(true, 0, "LPA:", 0, 4) || trimmed.startsWith("1$");
    }

    /** The SM-DP+ address, cleaned for display, or "" when the code has none. */
    static String address(String code) {
        String[] parts = split(code);
        if (parts.length < 2) return "";
        StringBuilder out = new StringBuilder();
        for (char c : parts[1].trim().toCharArray()) {
            // Only printable ASCII: a server name never needs more, and look-alikes would mislead.
            out.append(c > 0x20 && c < 0x7F ? c : '?');
            if (out.length() == MAX_ADDRESS_LENGTH) {
                out.append('…');
                break;
            }
        }
        return out.toString();
    }

    /** For logs: keeps the server address and hides everything that could be used to install. */
    static String redact(String code) {
        String address = address(code);
        return address.isEmpty() ? "LPA:***" : "LPA:1$" + address + "$***";
    }

    private static String[] split(String code) {
        if (code == null) return new String[0];
        String body = code.trim();
        if (body.regionMatches(true, 0, "LPA:", 0, 4)) body = body.substring(4);
        return body.split("\\$", -1);
    }
}
