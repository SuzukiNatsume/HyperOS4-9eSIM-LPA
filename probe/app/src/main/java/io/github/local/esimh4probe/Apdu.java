package io.github.local.esimh4probe;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Hex, SHA-256 and ISO-7816-4 APDU helpers. No Android imports, so the JVM unit tests cover it.
 */
final class Apdu {
    static final int MAX_GET_RESPONSE_CHUNKS = 32;

    private static final char[] HEX_LOWER = "0123456789abcdef".toCharArray();
    private static final char[] HEX_UPPER = "0123456789ABCDEF".toCharArray();

    interface Transceiver {
        byte[] transmit(byte[] command) throws Exception;
    }

    private Apdu() {}

    /** Sends a command and resolves 6CXX and 61XX answers, see {@link #complete}. */
    static byte[] transceive(Transceiver tx, byte[] command) throws Exception {
        if (command == null || command.length < 4) {
            throw new IllegalArgumentException("Invalid APDU command");
        }
        return complete(tx, command, tx.transmit(command));
    }

    /** True when the card asks for another command (6CXX or 61XX) before the answer is complete. */
    static boolean isIncomplete(byte[] response) {
        if (response == null || response.length < 2) return false;
        return (response.length == 2 && (response[0] & 0xFF) == 0x6C)
                || (response[response.length - 2] & 0xFF) == 0x61;
    }

    /**
     * Finishes an exchange whose first response is already known: 6CXX repeats the command with
     * the Le the card asked for, and 61XX collects the rest with GET RESPONSE (00 C0 00 00 XX),
     * at most {@link #MAX_GET_RESPONSE_CHUNKS} times.
     */
    static byte[] complete(Transceiver tx, byte[] command, byte[] response) throws Exception {
        byte[] resp = requireResponse(response, "Invalid APDU response");
        if ((command[1] & 0xFF) == 0xC0) {
            return resp;
        }
        if (resp.length == 2 && (resp[0] & 0xFF) == 0x6C) {
            resp = requireResponse(tx.transmit(withLe(command, resp[1])), "Invalid APDU response after 6CXX retry");
        }
        if ((resp[resp.length - 2] & 0xFF) != 0x61) {
            return resp;
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int chunks = 0;
        while ((resp[resp.length - 2] & 0xFF) == 0x61) {
            if (++chunks > MAX_GET_RESPONSE_CHUNKS) {
                throw new IllegalStateException("GET RESPONSE chain exceeded " + MAX_GET_RESPONSE_CHUNKS + " chunks");
            }
            out.write(resp, 0, resp.length - 2);
            resp = requireResponse(tx.transmit(getResponse(resp[resp.length - 1])), "Invalid GET RESPONSE chunk");
            if (resp.length == 2 && (resp[0] & 0xFF) == 0x6C) {
                resp = requireResponse(tx.transmit(getResponse(resp[1])), "Invalid GET RESPONSE 6CXX retry");
            }
        }
        out.write(resp, 0, resp.length);
        return out.toByteArray();
    }

    private static byte[] requireResponse(byte[] response, String message) {
        if (response == null || response.length < 2) {
            throw new IllegalStateException(message);
        }
        return response;
    }

    private static byte[] getResponse(byte le) {
        return new byte[]{0x00, (byte) 0xC0, 0x00, 0x00, le};
    }

    /** The command with Le set to {@code le}, whichever ISO case it is. */
    private static byte[] withLe(byte[] command, byte le) {
        boolean hasNoLe = command.length == 4
                || (command.length > 5 && command.length == 5 + (command[4] & 0xFF));
        byte[] out = new byte[hasNoLe ? command.length + 1 : command.length];
        System.arraycopy(command, 0, out, 0, command.length);
        out[out.length - 1] = le;
        return out;
    }

    /** Builds a command from the arguments of TelephonyManager's transmit call ({@code p3} may be -1). */
    static byte[] build(int cla, int ins, int p1, int p2, int p3, String data) {
        byte[] body = data == null || data.isEmpty() ? new byte[0] : fromHex(data);
        if (p3 < 0 && body.length == 0) {
            return new byte[]{(byte) cla, (byte) ins, (byte) p1, (byte) p2};
        }
        byte[] out = new byte[5 + body.length];
        out[0] = (byte) cla;
        out[1] = (byte) ins;
        out[2] = (byte) p1;
        out[3] = (byte) p2;
        out[4] = (byte) p3;
        System.arraycopy(body, 0, out, 5, body.length);
        return out;
    }

    static boolean isValidEid(String eid) {
        if (eid == null) return false;
        String s = eid.trim();
        if (s.length() != 32) return false;
        for (int i = 0; i < 32; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    /** The EID (tag 5A, 16 bytes) in a successful GetEUICCData response, or null. */
    static String extractEid(byte[] bytes) {
        if (bytes == null || bytes.length < 20) return null;
        if ((bytes[bytes.length - 2] & 0xFF) != 0x90 || (bytes[bytes.length - 1] & 0xFF) != 0x00) {
            return null;
        }
        for (int i = 0; i + 18 <= bytes.length - 2; i++) {
            if ((bytes[i] & 0xFF) == 0x5A && (bytes[i + 1] & 0xFF) == 16) {
                String candidate = toHexUpper(bytes, i + 2, 16);
                if (isValidEid(candidate)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    static String hash(String value) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.US_ASCII));
        return toHex(digest, 0, digest.length, HEX_LOWER);
    }

    static String toHexUpper(byte[] bytes) {
        return toHexUpper(bytes, 0, bytes.length);
    }

    static String toHexUpper(byte[] bytes, int offset, int length) {
        return toHex(bytes, offset, length, HEX_UPPER);
    }

    private static String toHex(byte[] bytes, int offset, int length, char[] digits) {
        char[] out = new char[length * 2];
        for (int i = 0; i < length; i++) {
            int v = bytes[offset + i] & 0xFF;
            out[i * 2] = digits[v >>> 4];
            out[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(out);
    }

    static byte[] fromHex(String hex) {
        int len = hex.length();
        if ((len & 1) != 0) {
            throw new IllegalArgumentException("Odd hex string length: " + len);
        }
        byte[] out = new byte[len >>> 1];
        for (int i = 0; i < len; i += 2) {
            int hi = Character.digit(hex.charAt(i), 16);
            int lo = Character.digit(hex.charAt(i + 1), 16);
            if (hi < 0 || lo < 0) {
                // The input can hold card data, so it is not part of the message.
                throw new IllegalArgumentException("Invalid hex character at " + i);
            }
            out[i >>> 1] = (byte) ((hi << 4) | lo);
        }
        return out;
    }
}
