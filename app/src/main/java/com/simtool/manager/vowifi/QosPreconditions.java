package com.simtool.manager.vowifi;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * RFC 3312 segmented QoS preconditions parser & answerer (from the UAS / answerer perspective).
 */
public final class QosPreconditions {

    public final boolean present;
    private int peerCurrent;
    private int localRequired;
    private int peerRequired;
    private final List<String> desired = new ArrayList<>();

    private QosPreconditions(boolean present) {
        this.present = present;
    }

    public static QosPreconditions parse(byte[] sdp) {
        QosPreconditions acc = new QosPreconditions(false);
        if (sdp == null || sdp.length == 0) return acc;
        boolean found = false;
        String text = new String(sdp, StandardCharsets.US_ASCII);
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (!line.startsWith("a=curr:") && !line.startsWith("a=des:") && !line.startsWith("a=conf:")) {
                continue;
            }
            String[] p = line.split("\\s+");
            String kind = p[0];
            if (!kind.endsWith(":qos")) continue;
            found = true;
            boolean isDes = "a=des:qos".equals(kind);
            if (p.length != (isDes ? 4 : 3)) continue;
            String segment = p[isDes ? 2 : 1];
            int mask = inverse(dirMask(p[isDes ? 3 : 2]));
            if (!"local".equals(segment) && !"remote".equals(segment)) continue;
            String answerSeg = "local".equals(segment) ? "remote" : "local";
            if (isDes) {
                String strength = p[1];
                if (!Arrays.asList("none", "optional", "mandatory").contains(strength)) continue;
                acc.desired.add("a=des:qos " + strength + " " + answerSeg + " " + dirName(mask));
                if ("mandatory".equals(strength)) {
                    if ("local".equals(answerSeg)) acc.localRequired |= mask;
                    else acc.peerRequired |= mask;
                }
            } else if ("a=curr:qos".equals(kind) && "local".equals(segment)) {
                acc.peerCurrent |= mask;
            }
        }
        QosPreconditions res = new QosPreconditions(found);
        res.peerCurrent = acc.peerCurrent;
        res.localRequired = acc.localRequired;
        res.peerRequired = acc.peerRequired;
        res.desired.addAll(acc.desired);
        return res;
    }

    public boolean ready(boolean localAvailable) {
        return (localAvailable || localRequired == 0) && ((peerCurrent & peerRequired) == peerRequired);
    }

    public String answerAttributes(boolean localAvailable) {
        if (!present) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("a=curr:qos local ").append(localAvailable ? "sendrecv" : "none").append("\r\n");
        sb.append("a=curr:qos remote ").append(dirName(peerCurrent)).append("\r\n");
        for (String line : desired) {
            sb.append(line).append("\r\n");
        }
        int missing = peerRequired & ~peerCurrent;
        if (missing != 0) {
            sb.append("a=conf:qos remote ").append(dirName(missing)).append("\r\n");
        }
        return sb.toString();
    }

    private static int dirMask(String dir) {
        if ("send".equals(dir)) return 1;
        if ("recv".equals(dir)) return 2;
        if ("sendrecv".equals(dir)) return 3;
        return 0;
    }

    private static int inverse(int mask) {
        return (mask & 1) * 2 + (mask & 2) / 2;
    }

    private static String dirName(int mask) {
        String[] names = {"none", "send", "recv", "sendrecv"};
        return names[mask & 3];
    }
}
