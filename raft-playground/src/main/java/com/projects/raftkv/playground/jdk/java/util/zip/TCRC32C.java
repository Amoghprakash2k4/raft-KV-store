package com.projects.raftkv.playground.jdk.java.util.zip;

import java.util.zip.Checksum;

/** {@link java.util.zip.CRC32C} (Castagnoli polynomial, reflected 0x82F63B78) for the browser build, table-driven. */
public final class TCRC32C implements Checksum {
    private static final int[] TABLE = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int c = i;
            for (int k = 0; k < 8; k++) c = (c & 1) != 0 ? (c >>> 1) ^ 0x82F63B78 : c >>> 1;
            TABLE[i] = c;
        }
    }

    private int crc = ~0;

    @Override public void update(int b) { crc = TABLE[(crc ^ b) & 0xff] ^ (crc >>> 8); }

    @Override public void update(byte[] b) { update(b, 0, b.length); }

    @Override public void update(byte[] b, int off, int len) {
        for (int i = off; i < off + len; i++) update(b[i]);
    }

    @Override public long getValue() { return ~crc & 0xffffffffL; }

    @Override public void reset() { crc = ~0; }
}
