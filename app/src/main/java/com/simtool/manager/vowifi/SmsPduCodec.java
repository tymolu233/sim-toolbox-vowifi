package com.simtool.manager.vowifi;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 3GPP TS 24.011 (RP-DATA / RP-ACK) + TS 23.040 (SMS-DELIVER / SMS-SUBMIT) PDU codec
 * for SMS-over-IP (application/vnd.3gpp.sms).
 */
public final class SmsPduCodec {

    private static final String GSM7_BASIC =
            "@£$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞ\u001BÆæßÉ !\"#¤%&'()*+,-./0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà";

    public static final class DecodedSms {
        public final int rpMr;
        public final String smsc;
        public final String sender;
        public final String timestamp;
        public final String text;
        public final int concatRef;
        public final int concatTotal;
        public final int concatSeq;

        DecodedSms(int rpMr, String smsc, String sender, String timestamp, String text) {
            this(rpMr, smsc, sender, timestamp, text, -1, 1, 1);
        }

        public DecodedSms(int rpMr, String smsc, String sender, String timestamp, String text,
                          int concatRef, int concatTotal, int concatSeq) {
            this.rpMr = rpMr;
            this.smsc = smsc;
            this.sender = sender;
            this.timestamp = timestamp;
            this.text = text;
            this.concatRef = concatRef;
            this.concatTotal = concatTotal;
            this.concatSeq = concatSeq;
        }

        public boolean isMultipart() {
            return concatRef >= 0 && concatTotal > 1 && concatSeq >= 1 && concatSeq <= concatTotal;
        }
    }

    private SmsPduCodec() {}

    public static boolean isRpAck(byte[] raw) {
        return raw != null && raw.length >= 2 && (raw[0] & 0xFF) == 0x02;
    }

    public static DecodedSms decodeMtRpData(byte[] raw) {
        if (raw == null || raw.length < 6) return null;
        int mti = raw[0] & 0xFF;
        if (mti != 0x01) { // RP-DATA (Network -> MS)
            return null;
        }
        int rpMr = raw[1] & 0xFF;
        int off = 2;

        // RP-Originator Address (SMSC)
        int smscLen = raw[off++] & 0xFF;
        String smsc = "";
        if (smscLen > 0 && off + smscLen <= raw.length) {
            smsc = decodeBcdPhone(raw, off, smscLen);
            off += smscLen;
        }
        // RP-Destination Address (length usually 0 on MT)
        if (off >= raw.length) return null;
        int destLen = raw[off++] & 0xFF;
        off += destLen;

        if (off >= raw.length) return null;
        int tpduLen = raw[off++] & 0xFF;
        if (off + tpduLen > raw.length || tpduLen < 12) return null;
        return decodeSmsDeliver(rpMr, smsc, raw, off, off + tpduLen);
    }

    public static byte[] buildRpAck(int rpMr) {
        return new byte[]{0x02, (byte) (rpMr & 0xFF)};
    }

    public static byte[] encodeMoRpData(int rpMr, String smsc, String recipient, String text) {
        byte[] rpDest = encodeBcdPhoneWithLength(smsc);
        byte[] tpdu = encodeSmsSubmit(rpMr & 0xFF, recipient, text);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x00); // RP-DATA (MS -> Network)
        out.write(rpMr & 0xFF);
        out.write(0x00); // RP-Originator length = 0
        out.write(rpDest, 0, rpDest.length);
        out.write(tpdu.length & 0xFF);
        out.write(tpdu, 0, tpdu.length);
        return out.toByteArray();
    }

    private static DecodedSms decodeSmsDeliver(int rpMr, String smsc, byte[] buf, int start, int end) {
        int off = start;
        int flags = buf[off++] & 0xFF;
        boolean hasUdh = (flags & 0x40) != 0;

        int oaDigits = buf[off++] & 0xFF;
        int oaType = buf[off++] & 0xFF;
        int oaOctets = (oaDigits + 1) / 2;
        String sender;
        if ((oaType & 0x70) == 0x50) {
            int septets = (oaDigits * 4) / 7;
            sender = decodeGsm7(buf, off, oaOctets, septets, 0);
        } else {
            sender = decodeBcdDigits(buf, off, oaOctets, (oaType & 0x70) == 0x10);
        }
        off += oaOctets;

        if (off + 9 > end) return null;
        off++; // TP-PID
        int dcs = buf[off++] & 0xFF;
        String ts = decodeTimestamp(buf, off);
        off += 7;

        if (off >= end) return null;
        int udl = buf[off++] & 0xFF;

        int concatRef = -1;
        int concatTotal = 1;
        int concatSeq = 1;
        if (hasUdh && off < end) {
            int udhl = buf[off] & 0xFF;
            int udhEnd = Math.min(end, off + 1 + udhl);
            int pos = off + 1;
            while (pos + 2 <= udhEnd) {
                int iei = buf[pos] & 0xFF;
                int ielen = buf[pos + 1] & 0xFF;
                pos += 2;
                if (pos + ielen > udhEnd) break;
                if (iei == 0x00 && ielen == 3) {
                    concatRef = buf[pos] & 0xFF;
                    concatTotal = buf[pos + 1] & 0xFF;
                    concatSeq = buf[pos + 2] & 0xFF;
                } else if (iei == 0x08 && ielen == 4) {
                    concatRef = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
                    concatTotal = buf[pos + 2] & 0xFF;
                    concatSeq = buf[pos + 3] & 0xFF;
                }
                pos += ielen;
            }
        }

        int charset = (dcs & 0x0C);
        String body;
        if (charset == 0x08) { // UCS-2
            int udhl = (hasUdh && off < end) ? (buf[off] & 0xFF) + 1 : 0;
            int dataStart = Math.min(end, off + udhl);
            int byteLen = Math.min(end - dataStart, Math.max(0, udl - udhl));
            body = new String(buf, dataStart, byteLen, StandardCharsets.UTF_16BE);
        } else if (charset == 0x04) { // 8-bit
            int udhl = (hasUdh && off < end) ? (buf[off] & 0xFF) + 1 : 0;
            int dataStart = Math.min(end, off + udhl);
            int byteLen = Math.min(end - dataStart, Math.max(0, udl - udhl));
            body = new String(buf, dataStart, byteLen, StandardCharsets.ISO_8859_1);
        } else { // GSM-7
            int skipSeptets = 0;
            if (hasUdh && off < end) {
                int udhlBytes = (buf[off] & 0xFF) + 1;
                skipSeptets = (udhlBytes * 8 + 6) / 7;
            }
            body = decodeGsm7(buf, off, end - off, udl, skipSeptets);
        }
        return new DecodedSms(rpMr, smsc, sender, ts, body, concatRef, concatTotal, concatSeq);
    }

    private static byte[] encodeSmsSubmit(int tpMr, String recipient, String text) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x01); // MTI=SMS-SUBMIT, no VPF
        out.write(tpMr & 0xFF);

        String clean = recipient.trim();
        boolean intl = clean.startsWith("+");
        String digits = clean.replaceAll("[^0-9]", "");
        out.write(digits.length() & 0xFF);
        out.write(intl ? 0x91 : 0x81);
        byte[] bcd = packBcdDigits(digits);
        out.write(bcd, 0, bcd.length);

        out.write(0x00); // TP-PID
        byte[] gsm7Septets = tryToGsm7Septets(text);
        if (gsm7Septets != null && gsm7Septets.length <= 160) {
            out.write(0x00); // DCS = GSM-7
            out.write(gsm7Septets.length & 0xFF);
            byte[] packed = packGsm7Septets(gsm7Septets);
            out.write(packed, 0, packed.length);
        } else {
            out.write(0x08); // DCS = UCS-2
            byte[] ucs2 = text.getBytes(StandardCharsets.UTF_16BE);
            int len = Math.min(140, ucs2.length);
            out.write(len & 0xFF);
            out.write(ucs2, 0, len);
        }
        return out.toByteArray();
    }

    private static byte[] tryToGsm7Septets(String text) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            int idx = GSM7_BASIC.indexOf(c);
            if (idx >= 0 && idx != 0x1B) {
                out.write(idx);
            } else {
                int ext = mapGsm7Ext(c);
                if (ext < 0) return null;
                out.write(0x1B);
                out.write(ext);
            }
        }
        return out.toByteArray();
    }

    private static int mapGsm7Ext(char c) {
        switch (c) {
            case '^': return 0x14;
            case '{': return 0x28;
            case '}': return 0x29;
            case '\\': return 0x2F;
            case '[': return 0x3C;
            case '~': return 0x3D;
            case ']': return 0x3E;
            case '|': return 0x40;
            case '€': return 0x65;
            default: return -1;
        }
    }

    private static byte[] packGsm7Septets(byte[] septets) {
        int outLen = (septets.length * 7 + 7) / 8;
        byte[] out = new byte[outLen];
        int bitPos = 0;
        for (byte s : septets) {
            int val = s & 0x7F;
            int byteIdx = bitPos / 8;
            int bitOff = bitPos % 8;
            out[byteIdx] |= (byte) ((val << bitOff) & 0xFF);
            if (bitOff > 1 && byteIdx + 1 < outLen) {
                out[byteIdx + 1] |= (byte) (val >>> (8 - bitOff));
            }
            bitPos += 7;
        }
        return out;
    }

    private static String decodeGsm7(byte[] buf, int off, int availBytes, int totalSeptets, int skipSeptets) {
        StringBuilder sb = new StringBuilder();
        boolean escaped = false;
        for (int s = skipSeptets; s < totalSeptets; s++) {
            int bitPos = s * 7;
            int byteIdx = off + (bitPos / 8);
            int bitOff = bitPos % 8;
            if (byteIdx >= off + availBytes) break;
            int val = (buf[byteIdx] & 0xFF) >>> bitOff;
            if (bitOff > 1 && byteIdx + 1 < off + availBytes) {
                val |= ((buf[byteIdx + 1] & 0xFF) << (8 - bitOff));
            }
            val &= 0x7F;
            if (escaped) {
                sb.append(decodeGsm7ExtChar(val));
                escaped = false;
            } else if (val == 0x1B) {
                escaped = true;
            } else if (val < GSM7_BASIC.length()) {
                sb.append(GSM7_BASIC.charAt(val));
            }
        }
        return sb.toString();
    }

    private static char decodeGsm7ExtChar(int code) {
        switch (code) {
            case 0x14: return '^';
            case 0x28: return '{';
            case 0x29: return '}';
            case 0x2F: return '\\';
            case 0x3C: return '[';
            case 0x3D: return '~';
            case 0x3E: return ']';
            case 0x40: return '|';
            case 0x65: return '€';
            default: return ' ';
        }
    }

    private static String decodeBcdPhone(byte[] buf, int off, int len) {
        if (len < 1) return "";
        int tonNpi = buf[off] & 0xFF;
        return decodeBcdDigits(buf, off + 1, len - 1, (tonNpi & 0x70) == 0x10);
    }

    private static String decodeBcdDigits(byte[] buf, int off, int len, boolean intlPrefix) {
        StringBuilder sb = new StringBuilder();
        if (intlPrefix) sb.append('+');
        for (int i = 0; i < len && off + i < buf.length; i++) {
            int b = buf[off + i] & 0xFF;
            int lo = b & 0x0F;
            int hi = (b >> 4) & 0x0F;
            if (lo < 10) sb.append((char) ('0' + lo));
            if (hi < 10) sb.append((char) ('0' + hi));
        }
        return sb.toString();
    }

    private static byte[] encodeBcdPhoneWithLength(String number) {
        String clean = number == null ? "" : number.trim();
        boolean intl = clean.startsWith("+");
        String digits = clean.replaceAll("[^0-9]", "");
        byte[] bcd = packBcdDigits(digits);
        byte[] out = new byte[2 + bcd.length];
        out[0] = (byte) (1 + bcd.length);
        out[1] = (byte) (intl ? 0x91 : 0x81);
        System.arraycopy(bcd, 0, out, 2, bcd.length);
        return out;
    }

    private static byte[] packBcdDigits(String digits) {
        int len = (digits.length() + 1) / 2;
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            int d1 = digits.charAt(i * 2) - '0';
            int d2 = (i * 2 + 1 < digits.length()) ? (digits.charAt(i * 2 + 1) - '0') : 0x0F;
            out[i] = (byte) ((d2 << 4) | (d1 & 0x0F));
        }
        return out;
    }

    private static String decodeTimestamp(byte[] buf, int off) {
        int[] vals = new int[6];
        for (int i = 0; i < 6; i++) {
            int b = buf[off + i] & 0xFF;
            vals[i] = (b & 0x0F) * 10 + ((b >> 4) & 0x0F);
        }
        return String.format(Locale.US, "20%02d-%02d-%02d %02d:%02d:%02d",
                vals[0], vals[1], vals[2], vals[3], vals[4], vals[5]);
    }
}
