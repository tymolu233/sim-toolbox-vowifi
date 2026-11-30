package com.simtool.manager.vowifi;

import android.content.Context;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * IMS SIP client over EspTunnel supporting:
 * - REGISTER with 3GPP AKA Digest (AKAv1-MD5 / AKAv2-MD5) & Security-Client/Security-Server Gm IPsec
 * - Periodic re-REGISTER keepalive
 * - Receiving MT SMS (SIP MESSAGE application/vnd.3gpp.sms) + RP-ACK
 * - Sending MO SMS (SIP MESSAGE application/vnd.3gpp.sms)
 */
public final class ImsSipClient implements EspTunnel.SipDatagramListener {

    public interface Events {
        void onRegistered(String ownNumber, String serviceRoutes);
        void onIncomingSms(SmsPduCodec.DecodedSms sms);
        void onCallStateChanged(ImsCallSession call);
        void onDisconnected(String reason);
    }

    static final class SipPacket {
        boolean isResponse;
        int statusCode;
        String statusReason = "";
        String method = "";
        String requestUri = "";
        final Map<String, List<String>> headers = new LinkedHashMap<>();
        byte[] body = new byte[0];

        String firstHeader(String name) {
            List<String> list = headers.get(name.toLowerCase(Locale.US));
            return (list == null || list.isEmpty()) ? "" : list.get(0);
        }

        List<String> allHeaders(String name) {
            List<String> list = headers.get(name.toLowerCase(Locale.US));
            return list == null ? new ArrayList<>() : list;
        }
    }

    private static final class MultipartBucket {
        final String sender;
        final String smsc;
        final String timestamp;
        final int total;
        final String[] parts;
        int receivedCount;
        boolean flushed;
        ScheduledFuture<?> timeoutTask;

        MultipartBucket(String sender, String smsc, String timestamp, int total) {
            this.sender = sender;
            this.smsc = smsc;
            this.timestamp = timestamp;
            this.total = total;
            this.parts = new String[total];
        }
    }

    private final Context context;
    private final int subId;
    private final IkeV2Client.IkeSession session;
    private final EspTunnel tunnel;
    private final IkeV2Client.Logger logger;
    private final Events events;

    private String realm;
    private String impi;
    private String impu;
    private final String pcscfIp;
    private final String callId = hexRandom(8);
    private final String localTag = hexRandom(5);
    private final String instanceId = UUID.randomUUID().toString();
    private final AtomicInteger cseq = new AtomicInteger(1);
    private final AtomicInteger rpMrGen = new AtomicInteger(1);
    private final Map<String, CompletableFuture<SipPacket>> pending = new ConcurrentHashMap<>();
    private final Map<String, Long> seenMessages = new ConcurrentHashMap<>();
    private final Map<String, Long> seenRpSegments = new ConcurrentHashMap<>();
    private final Map<String, MultipartBucket> multipartBuckets = new ConcurrentHashMap<>();
    private final ScheduledExecutorService smsTimer = Executors.newSingleThreadScheduledExecutor();

    private boolean useIsimAuth = false;
    private volatile boolean registered = false;
    private volatile String preferredSipUri = "";
    private volatile String displayNumber = "";
    private volatile String learnedSmsc = "";
    private volatile int grantedExpires = 7200;
    private final List<String> serviceRoutes = new ArrayList<>();
    private volatile String lastSecurityVerify = "";
    private volatile ImsCallSession activeCall = null;
    private Thread reRegisterThread;

    public ImsSipClient(Context context, int subId, IkeV2Client.IkeSession session,
                        EspTunnel tunnel, IkeV2Client.Logger logger, Events events) {
        this.context = context.getApplicationContext();
        this.subId = subId;
        this.session = session;
        this.tunnel = tunnel;
        this.logger = logger;
        this.events = events;

        this.realm = "ims.mnc" + session.paddedMnc + ".mcc" + session.mcc + ".3gppnetwork.org";
        this.impi = session.imsi + "@" + realm;
        this.impu = "sip:" + session.imsi + "@" + realm;
        this.pcscfIp = session.tunnelResult.pcscfIp4.isEmpty() ? "" : session.tunnelResult.pcscfIp4.get(0);
    }

    public String getOwnNumber() {
        return !preferredSipUri.isEmpty() ? preferredSipUri : impu;
    }

    public String getLearnedSmsc() {
        return learnedSmsc;
    }

    // ==================== Voice Call Controls ====================

    public synchronized void dial(String number) throws Exception {
        if (!registered) throw new IllegalStateException("请先启动 Wi-Fi Calling 并等待 IMS 注册在线");
        if (activeCall != null && activeCall.getState() != ImsCallSession.State.ENDED
                && activeCall.getState() != ImsCallSession.State.IDLE) {
            throw new IllegalStateException("当前已有通话正在进行中");
        }
        ImsCallSession call = ImsCallSession.createOutgoing(this, this::onCallSessionUpdated, number);
        activeCall = call;
        call.startOutgoing();
    }

    public synchronized void answerCall() {
        if (activeCall != null) {
            activeCall.answer();
        }
    }

    public synchronized void hangupCall() {
        if (activeCall != null) {
            activeCall.hangup();
        }
    }

    public void setCallMuted(boolean muted) {
        ImsCallSession c = activeCall;
        if (c != null) c.setMuted(muted);
    }

    public void setCallSpeaker(boolean speaker) {
        ImsCallSession c = activeCall;
        if (c != null) c.setSpeaker(speaker);
    }

    public void sendCallDtmf(char digit) {
        ImsCallSession c = activeCall;
        if (c != null) c.sendDtmf(digit);
    }

    public ImsCallSession getActiveCall() {
        return activeCall;
    }

    private void onCallSessionUpdated(ImsCallSession call) {
        if (call.getState() == ImsCallSession.State.ENDED && activeCall == call) {
            activeCall = null;
        }
        events.onCallStateChanged(call);
    }

    // Package-private helpers for ImsCallSession
    Context getContext() { return context; }
    EspTunnel getTunnel() { return tunnel; }
    IkeV2Client.Logger getLogger() { return logger; }
    String getLocalIp() { return tunnel.getLocalIp(); }
    String getRealm() { return realm; }
    String getContactUser() { return impi.contains("@") ? impi.substring(0, impi.indexOf('@')) : session.imsi; }
    List<String> getServiceRoutes() { return new ArrayList<>(serviceRoutes); }
    String getLastSecurityVerify() { return lastSecurityVerify; }
    int nextCseq() { return cseq.getAndIncrement(); }

    void sendGmRequest(byte[] sipBytes) throws Exception {
        EspTunnel.GmSa gm = tunnel.getGmSa();
        if (gm.active) {
            tunnel.sendSipGmProtected(pcscfIp, gm.portC, gm.srvPortS, gm.srvSpiS, sipBytes);
        } else {
            tunnel.sendSipPlain(pcscfIp, gm.portC, 5060, sipBytes);
        }
    }

    void sendGmResponse(byte[] sipBytes) throws Exception {
        EspTunnel.GmSa gm = tunnel.getGmSa();
        if (gm.active) {
            tunnel.sendSipGmProtected(pcscfIp, gm.portS, gm.srvPortC, gm.srvSpiC, sipBytes);
        } else {
            tunnel.sendSipPlain(pcscfIp, 5060, 5060, sipBytes);
        }
    }

    public void register() throws Exception {
        if (pcscfIp.isEmpty()) {
            throw new IOException("ePDG 未下发 P-CSCF IPv4 地址");
        }
        SimAuthClient.ImsIdentity id = SimAuthClient.readImsIdentity(
                context, subId, session.imsi, session.mcc, session.paddedMnc);
        this.realm = id.domain;
        this.impi = id.impi;
        this.impu = id.impu;
        this.useIsimAuth = id.fromIsim;
        if (!id.smsc.isEmpty() && learnedSmsc.isEmpty()) {
            learnedSmsc = id.smsc;
        }
        logger.log("  • IMS 身份来源: " + (useIsimAuth ? "ISIM" : "USIM/IMSI") + " (IMPI=" + impi + ")");
        if (!learnedSmsc.isEmpty()) {
            logger.log("  • 读取 SIM 短信中心: " + learnedSmsc);
        }

        int requestedExpiry = 600000;
        logger.log("[SIP 1/3] 向 P-CSCF (" + pcscfIp + ":5060) 发送初始 REGISTER...");
        SipPacket resp1 = sendRegister(requestedExpiry, null, null, false);
        if (resp1.statusCode == 423) {
            int minExp = parsePositiveInt(resp1.firstHeader("min-expires"), requestedExpiry);
            requestedExpiry = Math.max(minExp, requestedExpiry);
            resp1 = sendRegister(requestedExpiry, null, null, false);
        }
        if (resp1.statusCode == 200) {
            onRegister200(resp1, requestedExpiry);
            return;
        }
        if (resp1.statusCode != 401 && resp1.statusCode != 407) {
            logSipResponse("初始 REGISTER 响应", resp1);
            throw new IOException("IMS REGISTER 失败: " + resp1.statusCode + " " + resp1.statusReason);
        }

        // Handle 401/407 AKA Challenge (+ optional Gm Security-Server)
        for (int attempt = 0; attempt < 3; attempt++) {
            String wwwAuth = resp1.firstHeader("www-authenticate");
            if (wwwAuth.isEmpty()) wwwAuth = resp1.firstHeader("proxy-authenticate");
            if (wwwAuth.isEmpty()) {
                logSipResponse("401/407 响应", resp1);
                throw new IOException("SIP " + resp1.statusCode + " 缺少 WWW-Authenticate");
            }
            Map<String, String> authParams = parseAuthHeader(wwwAuth);
            logger.log("  • 401/407 Auth: alg=" + authParams.getOrDefault("algorithm", "?")
                    + ", qop=" + authParams.getOrDefault("qop", "none"));
            List<String> secSrvHeaders = resp1.allHeaders("security-server");
            if (!secSrvHeaders.isEmpty()) {
                setupGmSecurity(String.join(", ", secSrvHeaders));
            }

            String nonceB64 = authParams.getOrDefault("nonce", "");
            byte[] nonceBytes = Base64.decode(nonceB64, Base64.DEFAULT);
            if (nonceBytes.length < 32) {
                throw new IOException("SIP AKA nonce 长度不足: " + nonceBytes.length);
            }
            byte[] rand = Arrays.copyOfRange(nonceBytes, 0, 16);
            byte[] autn = Arrays.copyOfRange(nonceBytes, 16, 32);

            logger.log("[SIP 2/3] 收到 401 AKA 质询，调用本机 " + (useIsimAuth ? "ISIM" : "USIM") + " 卡鉴权...");
            SimAuthClient.AkaResult aka;
            try {
                aka = SimAuthClient.authenticateAka(context, subId, rand, autn, useIsimAuth);
            } catch (Exception e) {
                if (useIsimAuth) {
                    logger.log("  ! ISIM 鉴权失败，回退 USIM 鉴权: " + e.getMessage());
                    useIsimAuth = false;
                    aka = SimAuthClient.authenticateAka(context, subId, rand, autn, false);
                } else {
                    throw e;
                }
            }
            if (aka.syncFailure) {
                logger.log("  ! SIP AKA 同步失败，附带 auts 重试...");
                String authHeader = buildDigestHeader(authParams, "REGISTER", "sip:" + realm, new byte[0],
                        Base64.encodeToString(aka.auts, Base64.NO_WRAP));
                resp1 = sendRegister(requestedExpiry, authHeader, lastSecurityVerify, tunnel.getGmSa().active);
                if (resp1.statusCode == 200) {
                    onRegister200(resp1, requestedExpiry);
                    return;
                }
                continue;
            }

            EspTunnel.GmSa gm = tunnel.getGmSa();
            gm.ck = aka.ck;
            gm.ik = aka.ik;
            String authHeader = buildDigestHeader(authParams, "REGISTER", "sip:" + realm, aka.res, null);

            logger.log("[SIP 3/3] 发送带 AKA 鉴权的 REGISTER"
                    + (gm.active ? " (经 Gm IPsec port=" + gm.srvPortS + ")" : " (经 ESP 5060)") + "...");
            SipPacket resp2 = sendRegister(requestedExpiry, authHeader, lastSecurityVerify, gm.active);
            if (resp2.statusCode == 423) {
                int minExp = parsePositiveInt(resp2.firstHeader("min-expires"), requestedExpiry);
                requestedExpiry = Math.max(minExp, requestedExpiry);
                resp1 = sendRegister(requestedExpiry, null, lastSecurityVerify, gm.active);
                if (resp1.statusCode == 200) {
                    onRegister200(resp1, requestedExpiry);
                    return;
                }
                continue;
            }
            if (resp2.statusCode == 200) {
                onRegister200(resp2, requestedExpiry);
                return;
            }
            if ((resp2.statusCode == 401 || resp2.statusCode == 407) && attempt < 2) {
                resp1 = resp2;
                continue;
            }
            logSipResponse("REGISTER #2 响应", resp2);
            throw new IOException("IMS REGISTER #2 被拒绝: " + resp2.statusCode + " " + resp2.statusReason);
        }
        throw new IOException("IMS REGISTER 重试后仍未成功");
    }

    public void sendSms(String recipient, String smsc, String text) throws Exception {
        if (!registered) {
            throw new IllegalStateException("IMS 尚未注册在线");
        }
        String targetSmsc = (smsc != null && !smsc.trim().isEmpty()) ? smsc.trim() : learnedSmsc;
        if (targetSmsc.isEmpty()) {
            throw new IllegalStateException("未自动读取到短信中心，请在页面中手动输入运营商 SMSC 号码");
        }
        byte[] pdu = SmsPduCodec.encodeMoRpData(rpMrGen.getAndIncrement(), targetSmsc, recipient, text);

        int seq = cseq.getAndIncrement();
        String msgCallId = UUID.randomUUID().toString();
        String branch = "z9hG4bK-" + hexRandom(6);
        int viaPort = tunnel.getGmSa().active ? tunnel.getGmSa().portS : 5060;
        String senderUri = getOwnNumber();
        String reqUri = "sip:" + targetSmsc + "@" + realm + ";user=phone";

        StringBuilder sb = new StringBuilder();
        sb.append("MESSAGE ").append(reqUri).append(" SIP/2.0\r\n");
        sb.append("Via: SIP/2.0/UDP ").append(tunnel.getLocalIp()).append(":").append(viaPort)
                .append(";branch=").append(branch).append(";rport\r\n");
        sb.append("Max-Forwards: 70\r\n");
        for (String r : serviceRoutes) {
            sb.append("Route: ").append(r).append("\r\n");
        }
        sb.append("From: <").append(senderUri).append(">;tag=").append(hexRandom(6)).append("\r\n");
        sb.append("To: <").append(reqUri).append(">\r\n");
        sb.append("P-Preferred-Identity: <").append(senderUri).append(">\r\n");
        sb.append("P-Access-Network-Info: IEEE-802.11\r\n");
        sb.append("Request-Disposition: no-fork\r\n");
        sb.append("Accept: application/vnd.3gpp.sms\r\n");
        sb.append("Call-ID: ").append(msgCallId).append("\r\n");
        sb.append("CSeq: ").append(seq).append(" MESSAGE\r\n");
        if (!lastSecurityVerify.isEmpty()) {
            sb.append("Security-Verify: ").append(lastSecurityVerify).append("\r\n");
            sb.append("Supported: sec-agree\r\n");
            sb.append("Require: sec-agree\r\n");
            sb.append("Proxy-Require: sec-agree\r\n");
        }
        sb.append("User-Agent: SIMTool/1.1\r\n");
        sb.append("Content-Type: application/vnd.3gpp.sms\r\n");
        sb.append("Content-Length: ").append(pdu.length).append("\r\n\r\n");

        byte[] sipBytes = IkeCrypto.concat(sb.toString().getBytes(StandardCharsets.UTF_8), pdu);
        logger.log("→ 发送上行短信到 " + recipient + " (SMSC=" + targetSmsc + ")");
        SipPacket resp = sendAndWait(msgCallId, seq, sipBytes, tunnel.getGmSa().active, 12);
        if (resp.statusCode < 200 || resp.statusCode >= 300) {
            throw new IOException("短信发送失败: SIP " + resp.statusCode + " " + resp.statusReason);
        }
        logger.log("✓ 核心网已接收短信 (SIP " + resp.statusCode + ")");
    }

    public void stop() {
        registered = false;
        ImsCallSession c = activeCall;
        if (c != null) {
            try { c.hangup(); } catch (Exception ignored) {}
            activeCall = null;
        }
        if (reRegisterThread != null) {
            reRegisterThread.interrupt();
        }
        smsTimer.shutdownNow();
        seenMessages.clear();
        seenRpSegments.clear();
        multipartBuckets.clear();
        for (CompletableFuture<SipPacket> f : pending.values()) {
            f.cancel(true);
        }
        pending.clear();
    }

    private SipPacket sendRegister(int expiry, String authorization, String secVerify, boolean useGm)
            throws Exception {
        int seq = cseq.getAndIncrement();
        EspTunnel.GmSa gm = tunnel.getGmSa();
        // 3GPP TS 24.229: once Gm security-verify is active, Via port switches to client's port-s
        int viaPort = (secVerify != null && !secVerify.isEmpty()) ? gm.portS : gm.portC;
        String contactUser = impi.contains("@") ? impi.substring(0, impi.indexOf('@')) : session.imsi;
        String branch = "z9hG4bK" + hexRandom(4);

        StringBuilder sb = new StringBuilder();
        sb.append("REGISTER sip:").append(realm).append(" SIP/2.0\r\n");
        sb.append("Via: SIP/2.0/UDP ").append(tunnel.getLocalIp()).append(":").append(viaPort)
                .append(";branch=").append(branch).append(";rport\r\n");
        sb.append("Max-Forwards: 70\r\n");
        sb.append("From: <").append(impu).append(">;tag=").append(localTag).append("\r\n");
        sb.append("To: <").append(impu).append(">\r\n");
        sb.append("Contact: <sip:").append(contactUser).append("@").append(tunnel.getLocalIp())
                .append(":").append(gm.portS)
                .append(">;+g.3gpp.smsip;+g.3gpp.icsi-ref=\"urn%3Aurn-7%3A3gpp-service.ims.icsi.mmtel\"\r\n");
        sb.append("Call-ID: ").append(callId).append("\r\n");
        sb.append("CSeq: ").append(seq).append(" REGISTER\r\n");
        sb.append("Expires: ").append(expiry).append("\r\n");
        sb.append("Supported: path, sec-agree\r\n");
        sb.append("Require: sec-agree\r\n");
        sb.append("Proxy-Require: sec-agree\r\n");
        sb.append("P-Access-Network-Info: IEEE-802.11\r\n");

        String spiC = EspTunnel.spiToUnsignedDecimal(gm.spiC);
        String spiS = EspTunnel.spiToUnsignedDecimal(gm.spiS);
        String secCli = String.format(Locale.US,
                "ipsec-3gpp;alg=hmac-sha-1-96;ealg=aes-cbc;prot=esp;mod=trans;spi-c=%s;spi-s=%s;port-c=%d;port-s=%d,"
                        + "ipsec-3gpp;alg=hmac-sha-1-96;ealg=null;prot=esp;mod=trans;spi-c=%s;spi-s=%s;port-c=%d;port-s=%d",
                spiC, spiS, gm.portC, gm.portS,
                spiC, spiS, gm.portC, gm.portS);
        sb.append("Security-Client: ").append(secCli).append("\r\n");
        if (secVerify != null && !secVerify.isEmpty()) {
            sb.append("Security-Verify: ").append(secVerify).append("\r\n");
        }
        String authLine = (authorization != null && !authorization.isEmpty())
                ? authorization
                : String.format(Locale.US,
                        "Digest username=\"%s\", realm=\"%s\", nonce=\"\", uri=\"sip:%s\", response=\"\"",
                        impi, realm, realm);
        sb.append("Authorization: ").append(authLine).append("\r\n");
        sb.append("Content-Length: 0\r\n\r\n");

        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        logger.log("  • REGISTER len=" + bytes.length + "B (useGm=" + useGm + ", viaPort=" + viaPort + ", cseq=" + seq + ")");
        return sendAndWait(callId, seq, bytes, useGm, 12);
    }

    private SipPacket sendAndWait(String msgCallId, int seq, byte[] sipBytes, boolean useGm, int timeoutSec)
            throws Exception {
        String key = msgCallId + ":" + seq;
        CompletableFuture<SipPacket> future = new CompletableFuture<>();
        pending.put(key, future);
        try {
            EspTunnel.GmSa gm = tunnel.getGmSa();
            int maxAttempts = 3;
            long perAttemptSec = Math.max(3, timeoutSec / maxAttempts);
            for (int attempt = 0; attempt < maxAttempts; attempt++) {
                if (useGm && gm.active) {
                    tunnel.sendSipGmProtected(pcscfIp, gm.portC, gm.srvPortS, gm.srvSpiS, sipBytes);
                } else {
                    tunnel.sendSipPlain(pcscfIp, gm.portC, 5060, sipBytes);
                }
                try {
                    return future.get(perAttemptSec, TimeUnit.SECONDS);
                } catch (java.util.concurrent.TimeoutException e) {
                    if (attempt == maxAttempts - 1) {
                        throw new IOException("SIP 响应超时 (callId=" + msgCallId + ", cseq=" + seq + ")");
                    }
                    logger.log("  ! SIP 响应超时，重发一次...");
                }
            }
            throw new IOException("SIP 响应超时");
        } finally {
            pending.remove(key);
        }
    }

    private void onRegister200(SipPacket resp, int requestedExpiry) {
        registered = true;
        serviceRoutes.clear();
        for (String sr : resp.allHeaders("service-route")) {
            for (String item : sr.split(",")) {
                String t = item.trim();
                if (!t.isEmpty()) serviceRoutes.add(t);
            }
        }
        preferredSipUri = "";
        displayNumber = "";
        for (String pAssoc : resp.allHeaders("p-associated-uri")) {
            for (String item : pAssoc.split(",")) {
                String clean = item.trim().replace("<", "").replace(">", "");
                if (preferredSipUri.isEmpty() && clean.startsWith("sip:")) {
                    preferredSipUri = clean;
                } else if (displayNumber.isEmpty() && clean.startsWith("tel:")) {
                    displayNumber = clean.substring(4);
                }
            }
        }
        if (displayNumber.isEmpty()) {
            String raw = getOwnNumber().replace("tel:", "").replace("sip:", "");
            int at = raw.indexOf('@');
            displayNumber = at > 0 ? raw.substring(0, at) : raw;
        }
        int granted = parseGrantedExpires(resp, requestedExpiry);
        grantedExpires = Math.max(120, Math.min(7200, granted));
        logger.log("✓✓✓ IMS REGISTER 200 OK！已上线，号码/URI=" + getOwnNumber() + " (expires=" + grantedExpires + "s)");
        if (!serviceRoutes.isEmpty()) {
            logger.log("  • Service-Route: " + String.join(", ", serviceRoutes));
        }
        events.onRegistered(displayNumber, String.join(", ", serviceRoutes));
        startReRegisterLoop();
        subscribeRegEventAsync();
    }

    private int parseGrantedExpires(SipPacket resp, int fallback) {
        int global = parsePositiveInt(resp.firstHeader("expires"), fallback);
        for (String contact : resp.allHeaders("contact")) {
            for (String item : contact.split(",")) {
                String exp = extractParam(item, "expires");
                if (!exp.isEmpty()) {
                    return parsePositiveInt(exp, global);
                }
            }
        }
        return global;
    }

    private static int parsePositiveInt(String text, int fallback) {
        if (text == null || text.trim().isEmpty()) return fallback;
        try {
            int val = Integer.parseInt(text.trim());
            return val > 0 ? val : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private void subscribeRegEventAsync() {
        Thread t = new Thread(() -> {
            try {
                String target = getOwnNumber();
                int seq = cseq.getAndIncrement();
                String subCallId = UUID.randomUUID().toString();
                EspTunnel.GmSa gm = tunnel.getGmSa();
                int viaPort = gm.active ? gm.portS : gm.portC;
                String contactUser = impi.contains("@") ? impi.substring(0, impi.indexOf('@')) : session.imsi;
                StringBuilder sb = new StringBuilder();
                sb.append("SUBSCRIBE ").append(target).append(" SIP/2.0\r\n");
                sb.append("Via: SIP/2.0/UDP ").append(tunnel.getLocalIp()).append(":").append(viaPort)
                        .append(";branch=z9hG4bK-").append(hexRandom(6)).append(";rport\r\n");
                sb.append("Max-Forwards: 70\r\n");
                for (String r : serviceRoutes) {
                    sb.append("Route: ").append(r).append("\r\n");
                }
                sb.append("From: <").append(target).append(">;tag=").append(hexRandom(6)).append("\r\n");
                sb.append("To: <").append(target).append(">\r\n");
                sb.append("Call-ID: ").append(subCallId).append("\r\n");
                sb.append("CSeq: ").append(seq).append(" SUBSCRIBE\r\n");
                sb.append("Contact: <sip:").append(contactUser).append("@").append(tunnel.getLocalIp())
                        .append(":").append(gm.portS).append(">\r\n");
                sb.append("Event: reg\r\n");
                sb.append("Accept: application/reginfo+xml\r\n");
                sb.append("Expires: 7200\r\n");
                if (!lastSecurityVerify.isEmpty()) {
                    sb.append("Supported: sec-agree\r\n");
                    sb.append("Require: sec-agree\r\n");
                    sb.append("Proxy-Require: sec-agree\r\n");
                    sb.append("Security-Verify: ").append(lastSecurityVerify).append("\r\n");
                }
                sb.append("P-Access-Network-Info: IEEE-802.11\r\n");
                sb.append("Content-Length: 0\r\n\r\n");
                byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
                SipPacket resp = sendAndWait(subCallId, seq, bytes, gm.active, 10);
                if (resp.statusCode == 489) {
                    logger.log("  • 运营商未启用 reg 事件订阅 (SIP 489，不影响短信收发)");
                } else {
                    logger.log("  • SUBSCRIBE reg 状态: SIP " + resp.statusCode + " " + resp.statusReason);
                }
            } catch (Exception e) {
                logger.log("  ! reg 订阅未就绪: " + e.getMessage());
            }
        }, "ims-reg-sub");
        t.setDaemon(true);
        t.start();
    }

    private void startReRegisterLoop() {
        if (reRegisterThread != null && reRegisterThread.isAlive()) return;
        reRegisterThread = new Thread(() -> {
            while (registered) {
                try {
                    long sleepMs = Math.max(60L, grantedExpires * 4L / 5L) * 1000L;
                    Thread.sleep(sleepMs);
                    if (!registered) break;
                    logger.log("↻ 执行定时 IMS 重注册保活...");
                    SipPacket r = sendRegister(grantedExpires, null, lastSecurityVerify, tunnel.getGmSa().active);
                    if (r.statusCode == 401 || r.statusCode == 407) {
                        register();
                    }
                } catch (InterruptedException e) {
                    break;
                } catch (Exception e) {
                    logger.log("  ! 重注册失败: " + e.getMessage());
                }
            }
        }, "ims-rereg");
        reRegisterThread.setDaemon(true);
        reRegisterThread.start();
    }

    @Override
    public void onSipDatagram(String srcIp, int srcPort, int dstPort, byte[] payload, boolean gmProtected) {
        SipPacket pkt = parseSipPacket(payload);
        if (pkt == null) return;
        String firstLine = pkt.isResponse
                ? ("SIP/2.0 " + pkt.statusCode + " " + pkt.statusReason)
                : (pkt.method + " " + pkt.requestUri);
        logger.log(String.format(Locale.US, "  ← SIP (%s:%d -> :%d, gm=%s): %s",
                srcIp, srcPort, dstPort, gmProtected, firstLine));

        if (pkt.isResponse) {
            ImsCallSession call = activeCall;
            if (call != null && call.matchesCallId(pkt.firstHeader("call-id"))) {
                call.onSipResponse(pkt);
                return;
            }
            if (pkt.statusCode == 100) return; // Trying
            String cseqHdr = pkt.firstHeader("cseq");
            String numStr = cseqHdr.trim().split("\\s+")[0];
            String key = pkt.firstHeader("call-id").trim() + ":" + numStr;
            CompletableFuture<SipPacket> f = pending.get(key);
            if (f != null) {
                f.complete(pkt);
            }
            return;
        }

        // Server-initiated request (INVITE, CANCEL, ACK, BYE, PRACK, UPDATE, MESSAGE, NOTIFY, OPTIONS)
        String m = pkt.method.toUpperCase(Locale.US);
        if ("INVITE".equals(m)) {
            synchronized (this) {
                if (activeCall != null && activeCall.matchesCallId(pkt.firstHeader("call-id"))) {
                    activeCall.onSipRequest(pkt);
                } else if (activeCall != null && activeCall.getState() != ImsCallSession.State.ENDED
                        && activeCall.getState() != ImsCallSession.State.IDLE) {
                    sendSimpleSipReply(pkt, srcPort, gmProtected, 486, "Busy Here");
                } else {
                    ImsCallSession incoming = ImsCallSession.createIncoming(this, this::onCallSessionUpdated, pkt);
                    activeCall = incoming;
                    incoming.startIncoming();
                }
            }
        } else if ("CANCEL".equals(m) || "ACK".equals(m) || "BYE".equals(m)
                || "PRACK".equals(m) || "UPDATE".equals(m)) {
            ImsCallSession call = activeCall;
            if (call != null && call.matchesCallId(pkt.firstHeader("call-id"))) {
                call.onSipRequest(pkt);
            } else if (!"ACK".equals(m)) {
                sendSimpleSipReply(pkt, srcPort, gmProtected, 481, "Call/Transaction Does Not Exist");
            }
        } else if ("MESSAGE".equals(m)) {
            handleIncomingMessage(pkt, srcPort, gmProtected);
        } else if ("NOTIFY".equals(m)) {
            String ev = pkt.firstHeader("event").split(";", 2)[0].trim();
            if ("reg".equalsIgnoreCase(ev)) {
                sendSimpleSipReply(pkt, srcPort, gmProtected, 200, "OK");
            } else {
                sendSimpleSipReply(pkt, srcPort, gmProtected, 489, "Bad Event");
            }
        } else {
            sendSimpleSipReply(pkt, srcPort, gmProtected, 200, "OK");
        }
    }

    @Override
    public void onTunnelClosed(String reason) {
        registered = false;
        events.onDisconnected(reason);
    }

    private void handleIncomingMessage(SipPacket req, int srcPort, boolean gmProtected) {
        sendSimpleSipReply(req, srcPort, gmProtected, 200, "OK");
        long now = System.currentTimeMillis();
        pruneOldEntries(seenMessages, now, 180_000L);
        String sipKey = req.firstHeader("call-id").trim() + ":" + req.firstHeader("cseq").trim();
        if (seenMessages.putIfAbsent(sipKey, now) != null) {
            logger.log("  • 忽略 SIP MESSAGE 重传");
            return;
        }
        String ctype = req.firstHeader("content-type").toLowerCase(Locale.US);
        if (ctype.contains("vnd.3gpp.sms")) {
            if (SmsPduCodec.isRpAck(req.body)) {
                logger.log("  ✓ 核心网已确认上行短信送达 (RP-ACK)");
                return;
            }
            SmsPduCodec.DecodedSms sms = SmsPduCodec.decodeMtRpData(req.body);
            if (sms != null) {
                if (!sms.smsc.isEmpty()) learnedSmsc = sms.smsc;
                String replyTarget = extractMessageReplyUri(req.firstHeader("from"));
                sendRpAckAsync(sms.rpMr, replyTarget, req.firstHeader("call-id"));

                pruneOldEntries(seenRpSegments, now, 120_000L);
                String rpKey = sms.sender + ":" + sms.rpMr + ":" + sms.concatRef + ":" + sms.concatSeq;
                if (seenRpSegments.putIfAbsent(rpKey, now) != null) {
                    logger.log("  • 忽略重复短信分片 (rpMr=" + sms.rpMr + ")");
                    return;
                }
                if (sms.isMultipart()) {
                    collectMultipartSms(sms);
                } else {
                    logger.log("★ 收到 Wi-Fi 短信 来自 " + sms.sender + ": " + sms.text);
                    events.onIncomingSms(sms);
                }
            }
        }
    }

    private void collectMultipartSms(SmsPduCodec.DecodedSms sms) {
        String key = sms.sender + ":" + sms.concatRef + ":" + sms.concatTotal;
        SmsPduCodec.DecodedSms readyToDeliver = null;
        synchronized (multipartBuckets) {
            MultipartBucket bucket = multipartBuckets.get(key);
            if (bucket == null) {
                bucket = new MultipartBucket(sms.sender, sms.smsc, sms.timestamp, sms.concatTotal);
                multipartBuckets.put(key, bucket);
            }
            int idx = sms.concatSeq - 1;
            if (bucket.parts[idx] == null) {
                bucket.receivedCount++;
            }
            bucket.parts[idx] = sms.text;
            logger.log("  • 收到长短信分片 " + sms.concatSeq + "/" + sms.concatTotal + " 来自 " + sms.sender);

            if (bucket.receivedCount >= bucket.total && !bucket.flushed) {
                bucket.flushed = true;
                if (bucket.timeoutTask != null) bucket.timeoutTask.cancel(false);
                multipartBuckets.remove(key);
                readyToDeliver = buildMergedSms(bucket);
            } else if (bucket.timeoutTask == null && !bucket.flushed) {
                final MultipartBucket targetBucket = bucket;
                bucket.timeoutTask = smsTimer.schedule(() -> {
                    SmsPduCodec.DecodedSms partial = null;
                    synchronized (multipartBuckets) {
                        if (!targetBucket.flushed) {
                            targetBucket.flushed = true;
                            multipartBuckets.remove(key);
                            partial = buildMergedSms(targetBucket);
                        }
                    }
                    if (partial != null) {
                        logger.log("★ 收到 Wi-Fi 长短信 (超时合并 " + targetBucket.receivedCount + "/"
                                + targetBucket.total + "段) 来自 " + partial.sender + ": " + partial.text);
                        events.onIncomingSms(partial);
                    }
                }, 15, TimeUnit.SECONDS);
            }
        }
        if (readyToDeliver != null) {
            logger.log("★ 收到完整 Wi-Fi 长短信 (" + sms.concatTotal + "段) 来自 "
                    + readyToDeliver.sender + ": " + readyToDeliver.text);
            events.onIncomingSms(readyToDeliver);
        }
    }

    private static SmsPduCodec.DecodedSms buildMergedSms(MultipartBucket bucket) {
        StringBuilder sb = new StringBuilder();
        for (String p : bucket.parts) {
            if (p != null) sb.append(p);
        }
        return new SmsPduCodec.DecodedSms(0, bucket.smsc, bucket.sender, bucket.timestamp,
                sb.toString(), -1, 1, 1);
    }

    private static void pruneOldEntries(Map<String, Long> map, long now, long ttlMs) {
        map.entrySet().removeIf(e -> now - e.getValue() > ttlMs);
    }

    private String extractMessageReplyUri(String fromHdr) {
        String uri = "";
        int l = fromHdr.indexOf('<');
        int r = fromHdr.indexOf('>');
        if (l >= 0 && r > l) {
            uri = fromHdr.substring(l + 1, r).trim();
        } else if (!fromHdr.isEmpty()) {
            uri = fromHdr.split(";", 2)[0].trim();
        }
        if (uri.startsWith("tel:")) {
            uri = "sip:" + uri.substring(4) + "@" + realm + ";user=phone";
        }
        if (!uri.startsWith("sip:") && !uri.startsWith("sips:")) {
            return (!learnedSmsc.isEmpty()) ? ("sip:" + learnedSmsc + "@" + realm + ";user=phone") : ("sip:" + realm);
        }
        return uri;
    }

    private void sendRpAckAsync(int rpMr, String replyTarget, String inReplyToCallId) {
        Thread t = new Thread(() -> {
            try {
                byte[] ack = SmsPduCodec.buildRpAck(rpMr);
                int seq = cseq.getAndIncrement();
                String ackCallId = UUID.randomUUID().toString();
                EspTunnel.GmSa gm = tunnel.getGmSa();
                int viaPort = gm.active ? gm.portS : 5060;
                String senderUri = getOwnNumber();
                String target = (replyTarget != null && !replyTarget.isEmpty()) ? replyTarget
                        : ((!learnedSmsc.isEmpty()) ? ("sip:" + learnedSmsc + "@" + realm + ";user=phone") : ("sip:" + realm));
                StringBuilder sb = new StringBuilder();
                sb.append("MESSAGE ").append(target).append(" SIP/2.0\r\n");
                sb.append("Via: SIP/2.0/UDP ").append(tunnel.getLocalIp()).append(":").append(viaPort)
                        .append(";branch=z9hG4bK-").append(hexRandom(6)).append(";rport\r\n");
                sb.append("Max-Forwards: 70\r\n");
                for (String r : serviceRoutes) {
                    sb.append("Route: ").append(r).append("\r\n");
                }
                sb.append("From: <").append(senderUri).append(">;tag=").append(hexRandom(6)).append("\r\n");
                sb.append("To: <").append(target).append(">\r\n");
                sb.append("P-Preferred-Identity: <").append(senderUri).append(">\r\n");
                sb.append("P-Access-Network-Info: IEEE-802.11\r\n");
                sb.append("Request-Disposition: no-fork\r\n");
                sb.append("Accept: application/vnd.3gpp.sms\r\n");
                sb.append("Call-ID: ").append(ackCallId).append("\r\n");
                sb.append("CSeq: ").append(seq).append(" MESSAGE\r\n");
                if (inReplyToCallId != null && !inReplyToCallId.trim().isEmpty()) {
                    sb.append("In-Reply-To: ").append(inReplyToCallId.trim()).append("\r\n");
                }
                if (!lastSecurityVerify.isEmpty()) {
                    sb.append("Security-Verify: ").append(lastSecurityVerify).append("\r\n");
                    sb.append("Supported: sec-agree\r\n");
                    sb.append("Require: sec-agree\r\n");
                    sb.append("Proxy-Require: sec-agree\r\n");
                }
                sb.append("User-Agent: SIMTool/1.1\r\n");
                sb.append("Content-Type: application/vnd.3gpp.sms\r\n");
                sb.append("Content-Length: ").append(ack.length).append("\r\n\r\n");
                byte[] bytes = IkeCrypto.concat(sb.toString().getBytes(StandardCharsets.UTF_8), ack);
                if (gm.active) {
                    tunnel.sendSipGmProtected(pcscfIp, gm.portC, gm.srvPortS, gm.srvSpiS, bytes);
                } else {
                    tunnel.sendSipPlain(pcscfIp, 5060, 5060, bytes);
                }
            } catch (Exception e) {
                logger.log("  ! 发送 RP-ACK 失败: " + e.getMessage());
            }
        }, "ims-rpack");
        t.setDaemon(true);
        t.start();
    }

    private void sendSimpleSipReply(SipPacket req, int srcPort, boolean gmProtected, int status, String reason) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("SIP/2.0 ").append(status).append(' ').append(reason).append("\r\n");
            for (String v : req.allHeaders("via")) sb.append("Via: ").append(v).append("\r\n");
            sb.append("From: ").append(req.firstHeader("from")).append("\r\n");
            String to = req.firstHeader("to");
            if (!to.contains("tag=")) to += ";tag=" + localTag;
            sb.append("To: ").append(to).append("\r\n");
            sb.append("Call-ID: ").append(req.firstHeader("call-id")).append("\r\n");
            sb.append("CSeq: ").append(req.firstHeader("cseq")).append("\r\n");
            sb.append("Content-Length: 0\r\n\r\n");
            byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
            EspTunnel.GmSa gm = tunnel.getGmSa();
            if (gmProtected && gm.active) {
                tunnel.sendSipGmProtected(pcscfIp, gm.portS, gm.srvPortC, gm.srvSpiC, bytes);
            } else {
                tunnel.sendSipPlain(pcscfIp, 5060, srcPort > 0 ? srcPort : 5060, bytes);
            }
        } catch (Exception ignored) {
        }
    }

    private void setupGmSecurity(String secServerHeader) {
        lastSecurityVerify = secServerHeader;
        logger.log("  • Security-Server: " + secServerHeader);
        String chosen = "";
        double bestScore = -1.0;
        for (String entry : secServerHeader.split(",")) {
            String t = entry.trim();
            if (!t.contains("ipsec-3gpp")) continue;
            String ealg = extractParam(t, "ealg");
            String alg = extractParam(t, "alg");
            boolean isNullEncr = ealg.isEmpty() || "null".equalsIgnoreCase(ealg);
            boolean encrOk = isNullEncr || "aes-cbc".equalsIgnoreCase(ealg);
            boolean algOk = alg.isEmpty() || alg.toLowerCase(Locale.US).contains("sha-1")
                    || alg.toLowerCase(Locale.US).contains("md5");
            if (encrOk && algOk) {
                // Prefer ealg=null when multiple offers tie, otherwise pick highest q
                double score = parseQValue(extractParam(t, "q")) + (isNullEncr ? 10.0 : 0.0);
                if (chosen.isEmpty() || score > bestScore) {
                    bestScore = score;
                    chosen = t;
                }
            }
        }
        if (chosen.isEmpty()) return;

        EspTunnel.GmSa gm = tunnel.getGmSa();
        String spiC = extractParam(chosen, "spi-c");
        String spiS = extractParam(chosen, "spi-s");
        String portC = extractParam(chosen, "port-c");
        String portS = extractParam(chosen, "port-s");
        String ealg = extractParam(chosen, "ealg");
        String alg = extractParam(chosen, "alg");

        if (!spiC.isEmpty()) gm.srvSpiC = EspTunnel.unsignedDecimalToSpi(spiC);
        if (!spiS.isEmpty()) gm.srvSpiS = EspTunnel.unsignedDecimalToSpi(spiS);
        if (!portC.isEmpty()) gm.srvPortC = Integer.parseInt(portC);
        if (!portS.isEmpty()) gm.srvPortS = Integer.parseInt(portS);
        gm.useAes = "aes-cbc".equalsIgnoreCase(ealg);
        gm.useSha1 = !alg.toLowerCase(Locale.US).contains("md5");
        gm.active = true;
        logger.log(String.format(Locale.US,
                "  ✓ 启用 Gm IPsec (ealg=%s, alg=%s, srvPortS=%d, srvPortC=%d, srvSpiS=%s)",
                gm.useAes ? "aes-cbc" : "null", gm.useSha1 ? "sha1" : "md5",
                gm.srvPortS, gm.srvPortC, EspTunnel.hex(gm.srvSpiS)));
    }

    private static double parseQValue(String qRaw) {
        if (qRaw == null || qRaw.isEmpty()) return 0.0;
        try {
            return Double.parseDouble(qRaw);
        } catch (NumberFormatException ignored) {
            return 0.0;
        }
    }

    private void logSipResponse(String prefix, SipPacket pkt) {
        logger.log("  [" + prefix + "] SIP/2.0 " + pkt.statusCode + " " + pkt.statusReason);
        for (Map.Entry<String, List<String>> e : pkt.headers.entrySet()) {
            for (String v : e.getValue()) {
                logger.log("    " + e.getKey() + ": " + v);
            }
        }
    }

    private String buildDigestHeader(Map<String, String> params, String method, String uri,
                                     byte[] passwordBytes, String auts) throws Exception {
        String user = impi;
        String r = params.getOrDefault("realm", realm);
        String nonce = params.getOrDefault("nonce", "");
        String alg = params.getOrDefault("algorithm", "AKAv1-MD5");
        String offeredQop = params.getOrDefault("qop", "");
        String opaque = params.getOrDefault("opaque", "");

        String nc = "00000001";
        String cnonce = hexRandom(4);
        String selectedQop = selectQop(offeredQop);
        boolean isAuts = auts != null && !auts.isEmpty();
        String response;
        if (isAuts) {
            response = "";
        } else {
            String ha1 = md5Hex(IkeCrypto.concat((user + ":" + r + ":").getBytes(StandardCharsets.UTF_8), passwordBytes));
            String a2 = "auth-int".equals(selectedQop)
                    ? (method + ":" + uri + ":" + md5Hex(new byte[0]))
                    : (method + ":" + uri);
            String ha2 = md5Hex(a2.getBytes(StandardCharsets.UTF_8));
            if (!selectedQop.isEmpty()) {
                response = md5Hex((ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":" + selectedQop + ":" + ha2)
                        .getBytes(StandardCharsets.UTF_8));
            } else {
                response = md5Hex((ha1 + ":" + nonce + ":" + ha2).getBytes(StandardCharsets.UTF_8));
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Digest username=\"").append(user).append("\",realm=\"").append(r)
                .append("\",nonce=\"").append(nonce).append("\",uri=\"").append(uri)
                .append("\",response=\"").append(response).append("\",algorithm=").append(alg);
        if (!isAuts && !selectedQop.isEmpty()) {
            sb.append(",qop=").append(selectedQop).append(",nc=").append(nc)
                    .append(",cnonce=\"").append(cnonce).append("\"");
        }
        if (!opaque.isEmpty()) {
            sb.append(",opaque=\"").append(opaque).append("\"");
        }
        if (isAuts) {
            sb.append(",auts=\"").append(auts).append("\"");
        }
        return sb.toString();
    }

    private static String selectQop(String offered) {
        if (offered == null || offered.trim().isEmpty()) return "";
        String fallback = "";
        for (String token : offered.split(",")) {
            String q = token.trim().toLowerCase(Locale.US);
            if ("auth".equals(q)) return "auth";
            if ("auth-int".equals(q) && fallback.isEmpty()) fallback = "auth-int";
        }
        return fallback;
    }

    // ==================== SIP Parser & Utils ====================

    private static SipPacket parseSipPacket(byte[] raw) {
        int split = -1;
        for (int i = 0; i <= raw.length - 4; i++) {
            if (raw[i] == '\r' && raw[i + 1] == '\n' && raw[i + 2] == '\r' && raw[i + 3] == '\n') {
                split = i;
                break;
            }
        }
        String headerText = new String(raw, 0, split >= 0 ? split : raw.length, StandardCharsets.UTF_8);
        String[] lines = headerText.split("\r\n");
        if (lines.length == 0) return null;

        SipPacket pkt = new SipPacket();
        String start = lines[0].trim();
        if (start.startsWith("SIP/2.0 ")) {
            pkt.isResponse = true;
            String[] parts = start.split("\\s+", 3);
            if (parts.length >= 2) pkt.statusCode = Integer.parseInt(parts[1]);
            if (parts.length >= 3) pkt.statusReason = parts[2];
        } else {
            String[] parts = start.split("\\s+", 3);
            if (parts.length < 2) return null;
            pkt.method = parts[0];
            pkt.requestUri = parts[1];
        }

        for (int i = 1; i < lines.length; i++) {
            int col = lines[i].indexOf(':');
            if (col <= 0) continue;
            String k = expandCompactHeader(lines[i].substring(0, col).trim().toLowerCase(Locale.US));
            String v = lines[i].substring(col + 1).trim();
            pkt.headers.computeIfAbsent(k, x -> new ArrayList<>()).add(v);
        }
        if (split >= 0 && split + 4 < raw.length) {
            pkt.body = Arrays.copyOfRange(raw, split + 4, raw.length);
        }
        return pkt;
    }

    private static String expandCompactHeader(String k) {
        switch (k) {
            case "v": return "via";
            case "f": return "from";
            case "t": return "to";
            case "i": return "call-id";
            case "m": return "contact";
            case "c": return "content-type";
            case "l": return "content-length";
            default: return k;
        }
    }

    private static Map<String, String> parseAuthHeader(String header) {
        Map<String, String> map = new LinkedHashMap<>();
        Matcher m = Pattern.compile("([a-zA-Z0-9_-]+)\\s*=\\s*(?:\"([^\"]*)\"|([^,\\s]+))").matcher(header);
        while (m.find()) {
            String val = m.group(2) != null ? m.group(2) : m.group(3);
            map.put(m.group(1).toLowerCase(Locale.US), val);
        }
        return map;
    }

    private static String extractParam(String text, String key) {
        Matcher m = Pattern.compile("(?i)(?:^|[;\\s,])" + Pattern.quote(key) + "=([^;\\s,]+)").matcher(text);
        return m.find() ? m.group(1).trim() : "";
    }

    private static String md5Hex(byte[] data) throws Exception {
        byte[] d = IkeCrypto.md5(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        return sb.toString();
    }

    private static String hexRandom(int bytes) {
        return EspTunnel.hex(IkeCrypto.randomBytes(bytes)).toLowerCase(Locale.US);
    }
}
