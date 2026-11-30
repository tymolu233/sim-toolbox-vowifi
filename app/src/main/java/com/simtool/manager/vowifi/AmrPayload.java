package com.simtool.manager.vowifi;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * RFC 4867 AMR-NB / AMR-WB storage frame <-> RTP payload converter
 * supporting both octet-aligned (octet-align=1) and bandwidth-efficient (octet-align=0).
 */
public final class AmrPayload {

    private static final int[] NB_BITS = {95, 103, 118, 134, 148, 159, 204, 244, 39, -1, -1, -1, -1, -1, -1, 0};
    private static final int[] WB_BITS = {132, 177, 253, 285, 317, 365, 397, 461, 477, 40, -1, -1, -1, -1, 0, 0};

    private AmrPayload() {}

    private static int bitsForToc(int toc, boolean wide) throws IOException {
        int size = (wide ? WB_BITS : NB_BITS)[(toc >> 3) & 0x0F];
        if (size < 0) throw new IOException("Reserved AMR frame type: " + ((toc >> 3) & 0x0F));
        return size;
    }

    public static byte[] packet(byte[] storageFrame, boolean wide, boolean aligned) throws IOException {
        if (storageFrame.length == 0 || (storageFrame[0] & 0x83) != 0) {
            throw new IOException("Invalid AMR storage ToC");
        }
        int bits = bitsForToc(storageFrame[0], wide);
        if (storageFrame.length != 1 + (bits + 7) / 8) {
            throw new IOException("Invalid AMR storage frame length: " + storageFrame.length);
        }
        if (aligned) {
            byte[] out = new byte[storageFrame.length + 1];
            out[0] = (byte) 0xF0; // CMR = 15 (no mode request)
            System.arraycopy(storageFrame, 0, out, 1, storageFrame.length);
            return out;
        }
        byte[] out = new byte[(10 + bits + 7) / 8];
        putBits(out, 0, 4, 15); // CMR = 15
        putBits(out, 4, 6, (storageFrame[0] & 0x7C) >> 2); // F(0) + FT(4) + Q(1)
        for (int i = 0; i < bits; i++) {
            putBits(out, 10 + i, 1, getBits(storageFrame, 8 + i, 1));
        }
        return out;
    }

    public static List<byte[]> frames(byte[] rtpPayload, boolean wide, boolean aligned) throws IOException {
        if (rtpPayload.length < 2) throw new IOException("Truncated AMR RTP payload");
        if (aligned && (rtpPayload[0] & 0x0F) != 0) throw new IOException("Invalid AMR CMR padding");
        List<Integer> tocs = new ArrayList<>();
        int bitOff = aligned ? 8 : 4;
        int toc;
        do {
            if (tocs.size() >= 50 || bitOff + (aligned ? 8 : 6) > rtpPayload.length * 8) {
                throw new IOException("Invalid AMR ToC list");
            }
            toc = aligned ? getBits(rtpPayload, bitOff, 8) : (getBits(rtpPayload, bitOff, 6) << 2);
            bitOff += aligned ? 8 : 6;
            if ((toc & 3) != 0) throw new IOException("Invalid AMR ToC padding");
            bitsForToc(toc, wide);
            tocs.add(toc);
        } while ((toc & 0x80) != 0);

        List<byte[]> result = new ArrayList<>(tocs.size());
        for (int hdr : tocs) {
            int bits = bitsForToc(hdr, wide);
            int advance = aligned ? ((bits + 7) / 8) * 8 : bits;
            if (bitOff + advance > rtpPayload.length * 8) {
                throw new IOException("Truncated AMR speech frame");
            }
            byte[] frame = new byte[1 + (bits + 7) / 8];
            frame[0] = (byte) (hdr & 0x7C);
            for (int i = 0; i < bits; i++) {
                putBits(frame, 8 + i, 1, getBits(rtpPayload, bitOff + i, 1));
            }
            bitOff += advance;
            result.add(frame);
        }
        return result;
    }

    private static int getBits(byte[] data, int bitOff, int count) {
        int val = 0;
        for (int i = 0; i < count; i++) {
            val = (val << 1) | ((data[(bitOff + i) / 8] >> (7 - (bitOff + i) % 8)) & 1);
        }
        return val;
    }

    private static void putBits(byte[] data, int bitOff, int count, int value) {
        for (int i = 0; i < count; i++) {
            if (((value >> (count - 1 - i)) & 1) != 0) {
                data[(bitOff + i) / 8] |= (byte) (1 << (7 - (bitOff + i) % 8));
            }
        }
    }
}
