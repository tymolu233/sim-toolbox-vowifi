package com.simtool.manager.vowifi;

import android.content.Context;
import android.util.Base64;

import com.simtool.manager.ShellExecutor;
import com.simtool.manager.ShizukuShell;

import java.util.Arrays;
import java.util.Locale;

/**
 * App-side wrapper invoking SimAuthBridge as UID 1001 (radio) via Root.
 */
public final class SimAuthClient {

    public static final class AkaResult {
        public final boolean syncFailure;
        public final byte[] res;
        public final byte[] ck;
        public final byte[] ik;
        public final byte[] auts;

        private AkaResult(boolean syncFailure, byte[] res, byte[] ck, byte[] ik, byte[] auts) {
            this.syncFailure = syncFailure;
            this.res = res;
            this.ck = ck;
            this.ik = ik;
            this.auts = auts;
        }

        public static AkaResult success(byte[] res, byte[] ck, byte[] ik) {
            return new AkaResult(false, res, ck, ik, null);
        }

        public static AkaResult syncFail(byte[] auts) {
            return new AkaResult(true, null, null, null, auts);
        }
    }

    public static final class ImsIdentity {
        public final String impi;
        public final String impu;
        public final String domain;
        public final String smsc;
        public final boolean fromIsim;

        public ImsIdentity(String impi, String impu, String domain, String smsc, boolean fromIsim) {
            this.impi = impi;
            this.impu = impu;
            this.domain = domain;
            this.smsc = smsc;
            this.fromIsim = fromIsim;
        }
    }

    private SimAuthClient() {}

    public static String getImsi(Context context, int subId) throws Exception {
        String out = runBridge(context, "imsi " + subId);
        return out.trim();
    }

    public static ImsIdentity readImsIdentity(Context context, int subId,
                                            String fallbackImsi, String mcc, String paddedMnc) {
        String domain = "ims.mnc" + paddedMnc + ".mcc" + mcc + ".3gppnetwork.org";
        String impi = fallbackImsi + "@" + domain;
        String impu = "sip:" + fallbackImsi + "@" + domain;
        String isimImpi = "";
        String isimDomain = "";
        String isimImpu = "";
        String cleanSmsc = "";

        try {
            String raw = runBridge(context, "isim " + subId);
            for (String token : raw.split("\\|", -1)) {
                int eq = token.indexOf('=');
                if (eq <= 0) continue;
                String k = token.substring(0, eq).trim();
                String v = token.substring(eq + 1).trim();
                if ("impi".equals(k)) isimImpi = v;
                else if ("domain".equals(k)) isimDomain = v;
                else if ("impu".equals(k)) isimImpu = v;
                else if ("smsc".equals(k)) cleanSmsc = extractSmscNumber(v);
            }
        } catch (Exception ignored) {
        }

        if (!isimImpi.isEmpty() && !isimDomain.isEmpty() && !isimImpu.isEmpty()) {
            return new ImsIdentity(isimImpi, isimImpu, isimDomain, cleanSmsc, true);
        }
        return new ImsIdentity(impi, impu, domain, cleanSmsc, false);
    }

    private static String extractSmscNumber(String rawSmsc) {
        if (rawSmsc == null || rawSmsc.isEmpty()) return "";
        String trimmed = rawSmsc.trim();
        int quoteStart = trimmed.indexOf('"');
        if (quoteStart >= 0) {
            int quoteEnd = trimmed.indexOf('"', quoteStart + 1);
            if (quoteEnd > quoteStart) {
                trimmed = trimmed.substring(quoteStart + 1, quoteEnd).trim();
            }
        }
        int comma = trimmed.indexOf(',');
        if (comma > 0) trimmed = trimmed.substring(0, comma).trim();
        return trimmed.matches("\\+?[0-9]{3,20}") ? trimmed : "";
    }

    public static AkaResult authenticateAka(Context context, int subId, byte[] rand, byte[] autn) throws Exception {
        return authenticateAka(context, subId, rand, autn, false);
    }

    public static AkaResult authenticateAka(Context context, int subId, byte[] rand, byte[] autn,
                                            boolean useIsim) throws Exception {
        if (rand == null || rand.length != 16 || autn == null || autn.length != 16) {
            throw new IllegalArgumentException("RAND and AUTN must each be 16 bytes");
        }
        // USIM/ISIM AUTHENTICATE (3G/4G context) input: [len(RAND)=16][RAND][len(AUTN)=16][AUTN]
        byte[] challenge = new byte[34];
        challenge[0] = 0x10;
        System.arraycopy(rand, 0, challenge, 1, 16);
        challenge[17] = 0x10;
        System.arraycopy(autn, 0, challenge, 18, 16);

        int appType = useIsim ? 5 : 2;
        String b64Req = Base64.encodeToString(challenge, Base64.NO_WRAP);
        String b64Resp = runBridge(context, "auth " + subId + " '" + b64Req + "' " + appType);
        byte[] raw = Base64.decode(b64Resp.trim(), Base64.DEFAULT);
        if (raw.length < 2) {
            throw new IllegalStateException("USIM response too short: " + raw.length + " bytes");
        }

        int tag = raw[0] & 0xFF;
        if (tag == 0xDB) {
            int off = 1;
            int resLen = raw[off++] & 0xFF;
            if (off + resLen > raw.length) throw new IllegalStateException("Truncated RES");
            byte[] res = Arrays.copyOfRange(raw, off, off + resLen);
            off += resLen;

            int ckLen = raw[off++] & 0xFF;
            if (off + ckLen > raw.length) throw new IllegalStateException("Truncated CK");
            byte[] ck = Arrays.copyOfRange(raw, off, off + ckLen);
            off += ckLen;

            int ikLen = raw[off++] & 0xFF;
            if (off + ikLen > raw.length) throw new IllegalStateException("Truncated IK");
            byte[] ik = Arrays.copyOfRange(raw, off, off + ikLen);
            return AkaResult.success(res, ck, ik);
        }
        if (tag == 0xDC) {
            int autsLen = raw[1] & 0xFF;
            if (2 + autsLen > raw.length) throw new IllegalStateException("Truncated AUTS");
            byte[] auts = Arrays.copyOfRange(raw, 2, 2 + autsLen);
            return AkaResult.syncFail(auts);
        }
        throw new IllegalStateException(String.format(Locale.US, "Unexpected USIM auth tag: 0x%02X", tag));
    }

    private static volatile int preferredSuStrategy = 0;
    /** Debug only: when >= 0, use only this strategy index (0=su 1001, 1=su -u 1001, 2=su 2000, 3=root, 4=Shizuku). */
    private static volatile int forcedSuStrategy = -1;

    public static void setForcedStrategy(int idx) {
        forcedSuStrategy = idx;
    }

    private static String runBridge(Context context, String args) throws Exception {
        String apkPath = context.getApplicationInfo().sourceDir;
        String inner = "CLASSPATH='" + apkPath.replace("'", "'\\''")
                + "' app_process /system/bin com.simtool.manager.vowifi.SimAuthBridge " + args;
        String escaped = inner.replace("\"", "\\\"");
        String[] strategies = {
                "su 1001 -c \"" + escaped + "\"",       // Magisk / standard su (radio UID)
                "su -u 1001 -c \"" + escaped + "\"",    // KernelSU / APatch radio UID syntax
                "su 2000 -c \"" + escaped + "\"",       // Shell UID fallback
                inner,                                  // Root UID 0 fallback (inside runSu)
                inner                                   // 4: Shizuku (shell UID 2000 in ADB mode, no su needed)
        };

        String lastErr = "";
        int forced = forcedSuStrategy;
        boolean useForced = forced >= 0 && forced < strategies.length;
        int start = useForced ? forced : preferredSuStrategy;
        int attempts = useForced ? 1 : strategies.length;
        for (int attempt = 0; attempt < attempts; attempt++) {
            int idx = (start + attempt) % strategies.length;
            ShellExecutor.Result res = idx == 4
                    ? ShizukuShell.run(strategies[idx], 10)
                    : ShellExecutor.runSu(strategies[idx], 10);
            String combined = res.combined();
            for (String line : combined.split("\n")) {
                String t = line.trim();
                if (t.startsWith("OK:")) {
                    preferredSuStrategy = idx;
                    return t.substring(3);
                }
                if (t.startsWith("ERR:")) {
                    lastErr = t.substring(4);
                    // Only retry another su strategy if the command itself failed due to UID/permission
                    if (lastErr.contains("NullPointer") || lastErr.contains("Security")
                            || lastErr.contains("Permission") || lastErr.contains("uid")) {
                        break;
                    }
                    throw new IllegalStateException(lastErr);
                }
            }
            if (lastErr.isEmpty()) {
                lastErr = "SimAuthBridge failed (exit=" + res.exitCode + "): " + combined;
            }
        }
        throw new IllegalStateException(lastErr);
    }
}
