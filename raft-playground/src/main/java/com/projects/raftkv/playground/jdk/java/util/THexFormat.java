package com.projects.raftkv.playground.jdk.java.util;

/** The one use of {@link java.util.HexFormat} in the project (Bytes.toString): plain lower-case hex. */
public final class THexFormat {
    private static final THexFormat PLAIN = new THexFormat();

    private THexFormat() {}

    public static THexFormat of() { return PLAIN; }

    public String formatHex(byte[] bytes, int from, int to) {
        StringBuilder sb = new StringBuilder(2 * (to - from));
        for (int i = from; i < to; i++) {
            sb.append(Character.forDigit((bytes[i] >> 4) & 0xf, 16)).append(Character.forDigit(bytes[i] & 0xf, 16));
        }
        return sb.toString();
    }
}
