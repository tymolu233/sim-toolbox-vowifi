package com.simtool.manager.vowifi;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 3GPP IMS VoWiFi voice call session supporting both Outgoing (MO) and Incoming (MT) calls,
 * including 100rel (PRACK), RFC 3312 QoS preconditions (UPDATE), early media, and RTP audio.
 */
public final class ImsCallSession {

    public enum State {
        IDLE, DIALING, RINGING_OUT, INCOMING, CONNECTING, CONNECTED, ENDED
    }

    public interface Listener {
        void onCallUpdated(ImsCallSession session);
    }

    private static final String MMTEL_ICSI = "urn%3Aurn-7%3A3gpp-service.ims.icsi.mmtel";
    private static final String MMTEL_SERVICE = "urn:urn-7:3gpp-service.ims.icsi.mmtel";

    private final ImsSipClient sip;
    private final Listener listener;
    private final RtpAudioEngine audio;
    private final boolean incoming;

    private final String callId;
    private final String localTag;
    private final String peerDisplay;
    private final String targetUri;

    private volatile State state = State.IDLE;
    private volatile String statusText = "";
    private volatile long connectedAtMs = 0L;
    private volatile boolean closed = false;

    // Outgoing state
    private String inviteBranch = "";
    private int inviteCseq = 0;
    private byte[] lastInviteBytes;
    private volatile boolean provisionalOrFinalReceived = false;

    // Incoming state
    private ImsSipClient.SipPacket incomingInvite;
    private String localToHeader = "";
    private String incomingSdpAnswer = "";
    private boolean sentReliable183 = false;
    private boolean sent180Ringing = false;
    private QosPreconditions incomingQos;
    private int rseqCounter = 1;

    // Dialog routing
    private String remoteToHeader = "";
    private String remoteFromHeader = "";
    private String remoteTargetUri = "";
    private List<String> dialogRoutes = new ArrayList<>();

    private ImsCallSession(ImsSipClient sip, Listener listener, boolean incoming,
                           String callId, String peerDisplay, String targetUri) {
        this.sip = sip;
        this.listener = listener;
        this.incoming = incoming;
        this.callId = callId;
        this.localTag = randomHex(6);
        this.peerDisplay = peerDisplay;
        this.targetUri = targetUri;
        this.audio = new RtpAudioEngine(sip.getContext(), sip.getTunnel(), sip.getLogger());
        this.audio.setPeerName(peerDisplay);
    }

    public static ImsCallSession createOutgoing(ImsSipClient sip, Listener listener, String number) {
        String clean = number.trim().replaceAll("[\\s\\-()]", "");
        String target = "sip:" + clean + "@" + sip.getRealm() + ";user=phone";
        return new ImsCallSession(sip, listener, false, randomHex(10), clean, target);
    }

    public static ImsCallSession createIncoming(ImsSipClient sip, Listener listener,
                                                ImsSipClient.SipPacket invite) {
        String cid = invite.firstHeader("call-id").trim();
        String fromHdr = invite.firstHeader("from");
        String peer = extractDisplayNumber(fromHdr);
        ImsCallSession session = new ImsCallSession(sip, listener, true, cid, peer, "");
        session.incomingInvite = invite;
        session.remoteFromHeader = fromHdr;
        String toHdr = invite.firstHeader("to");
        session.localToHeader = toHdr.contains("tag=") ? toHdr : (toHdr + ";tag=" + session.localTag);
        session.remoteTargetUri = extractUri(invite.firstHeader("contact"));
        session.dialogRoutes = extractRecordRoutes(invite.allHeaders("record-route"), false);
        return session;
    }

    public boolean matchesCallId(String cid) {
        return cid != null && callId.equalsIgnoreCase(cid.trim());
    }

    public State getState() {
        return state;
    }

    public String getPeerDisplay() {
        return peerDisplay;
    }

    public String getStatusText() {
        return statusText;
    }

    public long getConnectedAtMs() {
        return connectedAtMs;
    }

    public boolean isIncoming() {
        return incoming;
    }

    public String getCodecLabel() {
        return audio.getCodecLabel();
    }

    public String getRtpStats() {
        return audio.getStatsText();
    }

    public boolean isMuted() {
        return audio.isMuted();
    }

    public boolean isSpeaker() {
        return audio.isSpeaker();
    }

    public boolean isRecording() {
        return audio.isRecording();
    }

    public String getRecordingFileName() {
        return audio.getRecordingFileName();
    }

    public void setMuted(boolean muted) {
        audio.setMuted(muted);
        notifyState();
    }

    public void setSpeaker(boolean speaker) {
        audio.setSpeaker(speaker);
        notifyState();
    }

    public void sendDtmf(char digit) {
        audio.queueDtmf(digit);
    }

    // ==================== Outgoing Flow (MO) ====================

    public void startOutgoing() {
        setState(State.DIALING, "正在呼叫 " + peerDisplay + "...");
        Thread t = new Thread(() -> {
            try {
                String sdp = audio.buildSdpOffer();
                inviteCseq = sip.nextCseq();
                inviteBranch = "z9hG4bK" + randomHex(5);
                lastInviteBytes = buildRequest("INVITE", targetUri, inviteCseq, inviteBranch,
                        sdp.getBytes(StandardCharsets.US_ASCII), false, null);
                sip.getLogger().log("☎ 拨打 Wi-Fi 语音: " + peerDisplay + " (INVITE " + lastInviteBytes.length + "B)");

                for (int attempt = 0; attempt < 3 && !closed && !provisionalOrFinalReceived; attempt++) {
                    sip.sendGmRequest(lastInviteBytes);
                    Thread.sleep(3000L);
                }
                if (!closed && !provisionalOrFinalReceived && state == State.DIALING) {
                    finishCall("呼叫无应答（超时）");
                }
            } catch (InterruptedException ignored) {
            } catch (Exception e) {
                finishCall("呼叫失败: " + e.getMessage());
            }
        }, "ims-call-mo");
        t.setDaemon(true);
        t.start();
    }

    // ==================== Incoming Flow (MT) ====================

    public void startIncoming() {
        Thread t = new Thread(() -> {
            try {
                sip.getLogger().log("☎ 收到 Wi-Fi 来电: " + peerDisplay);
                sendReply(incomingInvite, 100, "Trying", null, false);

                incomingQos = QosPreconditions.parse(incomingInvite.body);
                incomingSdpAnswer = audio.buildSdpAnswer(incomingInvite.body, incomingQos);

                String reqHdr = incomingInvite.firstHeader("require").toLowerCase(Locale.US);
                boolean require100Rel = reqHdr.contains("100rel");
                if (require100Rel || incomingQos.present) {
                    sentReliable183 = true;
                    sendReply(incomingInvite, 183, "Session Progress",
                            incomingSdpAnswer.getBytes(StandardCharsets.US_ASCII), true);
                    if (incomingQos.ready(true)) {
                        send180AndRing();
                    } else {
                        setState(State.CONNECTING, "正在协商来电媒体...");
                    }
                } else {
                    send180AndRing();
                }
            } catch (Exception e) {
                sip.getLogger().log("  ! 来电媒体协商失败: " + e.getMessage());
                try {
                    sendReply(incomingInvite, 488, "Not Acceptable Here", null, false);
                } catch (Exception ignored) {}
                finishCall("来电协商失败: " + e.getMessage());
            }
        }, "ims-call-mt");
        t.setDaemon(true);
        t.start();
    }

    private void send180AndRing() throws Exception {
        if (sent180Ringing || closed) return;
        sent180Ringing = true;
        sendReply(incomingInvite, 180, "Ringing", null, false);
        setState(State.INCOMING, "来电振铃中...");
    }

    public synchronized void answer() {
        if (!incoming || closed || state != State.INCOMING) return;
        setState(State.CONNECTING, "正在接通...");
        Thread t = new Thread(() -> {
            try {
                byte[] body = sentReliable183 ? new byte[0]
                        : incomingSdpAnswer.getBytes(StandardCharsets.US_ASCII);
                sendReply(incomingInvite, 200, "OK", body, false);
                audio.start();
                sip.getLogger().log("✓ 已接听来电: " + peerDisplay);
            } catch (Exception e) {
                finishCall("接听失败: " + e.getMessage());
            }
        }, "ims-call-ans");
        t.setDaemon(true);
        t.start();
    }

    public synchronized void hangup() {
        if (closed) return;
        State cur = state;
        closed = true;
        Thread t = new Thread(() -> {
            try {
                if (incoming) {
                    if (cur == State.INCOMING || cur == State.IDLE) {
                        sendReply(incomingInvite, 486, "Busy Here", null, false);
                        sip.getLogger().log("☎ 已拒接来电: " + peerDisplay);
                    } else if (!remoteTargetUri.isEmpty()) {
                        byte[] bye = buildRequest("BYE", remoteTargetUri, sip.nextCseq(),
                                "z9hG4bK" + randomHex(5), new byte[0], true, null);
                        sip.sendGmRequest(bye);
                        sip.getLogger().log("☎ 已挂断通话 (BYE)");
                    }
                } else {
                    if (cur == State.CONNECTED && !remoteTargetUri.isEmpty()) {
                        byte[] bye = buildRequest("BYE", remoteTargetUri, sip.nextCseq(),
                                "z9hG4bK" + randomHex(5), new byte[0], true, null);
                        sip.sendGmRequest(bye);
                        sip.getLogger().log("☎ 已挂断通话 (BYE)");
                    } else if (inviteCseq > 0) {
                        byte[] cancel = buildRequest("CANCEL", targetUri, inviteCseq,
                                inviteBranch, new byte[0], false, null);
                        sip.sendGmRequest(cancel);
                        sip.getLogger().log("☎ 已取消呼叫 (CANCEL)");
                    }
                }
            } catch (Exception e) {
                sip.getLogger().log("  ! 挂断信令异常: " + e.getMessage());
            } finally {
                audio.close();
                state = State.ENDED;
                statusText = "通话已结束";
                notifyState();
            }
        }, "ims-call-bye");
        t.setDaemon(true);
        t.start();
    }

    // ==================== Inbound SIP Signaling Dispatch ====================

    public synchronized void onSipResponse(ImsSipClient.SipPacket resp) {
        if (closed) return;
        String cseqHdr = resp.firstHeader("cseq").trim();
        String[] cseqParts = cseqHdr.split("\\s+");
        String method = cseqParts.length >= 2 ? cseqParts[1] : "";

        if (!"INVITE".equalsIgnoreCase(method)) {
            return; // PRACK / BYE / CANCEL 200 OK
        }

        provisionalOrFinalReceived = true;
        int code = resp.statusCode;

        if (code == 100) {
            setState(State.DIALING, "正在连接核心网...");
            return;
        }
        if (code > 100 && code < 200) {
            if (!resp.firstHeader("to").isEmpty()) {
                remoteToHeader = resp.firstHeader("to");
            }
            String contact = extractUri(resp.firstHeader("contact"));
            if (!contact.isEmpty()) remoteTargetUri = contact;
            List<String> rr = extractRecordRoutes(resp.allHeaders("record-route"), true);
            if (!rr.isEmpty()) dialogRoutes = rr;

            // Handle 100rel PRACK if required by P-CSCF
            String require = resp.firstHeader("require").toLowerCase(Locale.US);
            String rseq = resp.firstHeader("rseq").trim();
            if (require.contains("100rel") && !rseq.isEmpty()) {
                sendPrackAsync(rseq, cseqHdr);
            }

            if (resp.body != null && resp.body.length > 0) {
                try {
                    audio.applyRemoteSdp(resp.body);
                    audio.start();
                } catch (Exception e) {
                    sip.getLogger().log("  ! 早期媒体启动失败: " + e.getMessage());
                }
            }
            setState(State.RINGING_OUT, code == 180 ? "对方振铃中..." : "正在接通 (183)...");
            return;
        }

        if (code == 200) {
            remoteToHeader = resp.firstHeader("to");
            String contact = extractUri(resp.firstHeader("contact"));
            if (!contact.isEmpty()) remoteTargetUri = contact;
            List<String> rr = extractRecordRoutes(resp.allHeaders("record-route"), true);
            if (!rr.isEmpty()) dialogRoutes = rr;

            final String ackUri = remoteTargetUri.isEmpty() ? targetUri : remoteTargetUri;
            Thread t = new Thread(() -> {
                try {
                    byte[] ack = buildRequest("ACK", ackUri, inviteCseq,
                            "z9hG4bK" + randomHex(5), new byte[0], true, null);
                    sip.sendGmRequest(ack);
                    if (resp.body != null && resp.body.length > 0) {
                        audio.applyRemoteSdp(resp.body);
                    }
                    audio.start();
                    connectedAtMs = System.currentTimeMillis();
                    setState(State.CONNECTED, "通话中");
                    sip.getLogger().log("✓✓✓ 语音通话已接通: " + peerDisplay + " (" + audio.getCodecLabel() + ")");
                } catch (Exception e) {
                    finishCall("媒体建立失败: " + e.getMessage());
                }
            }, "ims-call-ack");
            t.setDaemon(true);
            t.start();
            return;
        }

        // 3xx / 4xx / 5xx / 6xx failure
        if (code >= 300) {
            remoteToHeader = resp.firstHeader("to");
            Thread t = new Thread(() -> {
                try {
                    byte[] ack = buildRequest("ACK", targetUri, inviteCseq,
                            inviteBranch, new byte[0], true, null);
                    sip.sendGmRequest(ack);
                } catch (Exception ignored) {}
                finishCall("呼叫被拒绝: SIP " + code + " " + resp.statusReason);
            }, "ims-call-errack");
            t.setDaemon(true);
            t.start();
        }
    }

    public synchronized void onSipRequest(ImsSipClient.SipPacket req) {
        if (closed && !"BYE".equalsIgnoreCase(req.method) && !"CANCEL".equalsIgnoreCase(req.method)) {
            return;
        }
        String m = req.method.toUpperCase(Locale.US);
        Thread t = new Thread(() -> {
            try {
                if ("PRACK".equals(m)) {
                    sendReply(req, 200, "OK", null, false);
                    if (incoming && !sent180Ringing && (incomingQos == null || incomingQos.ready(true))) {
                        send180AndRing();
                    }
                } else if ("UPDATE".equals(m)) {
                    byte[] ansBody = new byte[0];
                    if (req.body != null && req.body.length > 0) {
                        incomingQos = QosPreconditions.parse(req.body);
                        incomingSdpAnswer = audio.buildSdpAnswer(req.body, incomingQos);
                        ansBody = incomingSdpAnswer.getBytes(StandardCharsets.US_ASCII);
                    }
                    sendReply(req, 200, "OK", ansBody, false);
                    if (incoming && !sent180Ringing && (incomingQos == null || incomingQos.ready(true))) {
                        send180AndRing();
                    }
                } else if ("ACK".equals(m)) {
                    if (incoming && !closed) {
                        audio.start();
                        connectedAtMs = System.currentTimeMillis();
                        setState(State.CONNECTED, "通话中");
                        sip.getLogger().log("✓✓✓ 来电已接通: " + peerDisplay + " (" + audio.getCodecLabel() + ")");
                    }
                } else if ("CANCEL".equals(m)) {
                    sendReply(req, 200, "OK", null, false);
                    if (incomingInvite != null && state != State.CONNECTED) {
                        sendReply(incomingInvite, 487, "Request Terminated", null, false);
                    }
                    finishCall("对方已取消呼叫");
                } else if ("BYE".equals(m)) {
                    sendReply(req, 200, "OK", null, false);
                    finishCall("对方已挂断");
                } else if ("INVITE".equals(m)) {
                    // Re-INVITE inside dialog
                    byte[] ans = (req.body != null && req.body.length > 0)
                            ? audio.buildSdpAnswer(req.body, QosPreconditions.parse(req.body)).getBytes(StandardCharsets.US_ASCII)
                            : new byte[0];
                    sendReply(req, 200, "OK", ans, false);
                }
            } catch (Exception e) {
                sip.getLogger().log("  ! 通话信令处理异常 (" + m + "): " + e.getMessage());
            }
        }, "ims-call-req");
        t.setDaemon(true);
        t.start();
    }

    private void sendPrackAsync(String rseq, String inviteCseqHeader) {
        Thread t = new Thread(() -> {
            try {
                String target = remoteTargetUri.isEmpty() ? targetUri : remoteTargetUri;
                byte[] prack = buildRequest("PRACK", target, sip.nextCseq(),
                        "z9hG4bK" + randomHex(5), new byte[0], true, rseq + " " + inviteCseqHeader);
                sip.sendGmRequest(prack);
            } catch (Exception e) {
                sip.getLogger().log("  ! PRACK 发送失败: " + e.getMessage());
            }
        }, "ims-call-prack");
        t.setDaemon(true);
        t.start();
    }

    private void finishCall(String reason) {
        closed = true;
        audio.close();
        setState(State.ENDED, reason);
    }

    private void setState(State newState, String text) {
        this.state = newState;
        this.statusText = text;
        notifyState();
    }

    private void notifyState() {
        if (listener != null) {
            listener.onCallUpdated(this);
        }
    }

    // ==================== SIP Message Builders ====================

    private byte[] buildRequest(String method, String uri, int seq, String branch,
                                byte[] body, boolean inDialog, String rackHeader) {
        EspTunnel.GmSa gm = sip.getTunnel().getGmSa();
        int viaPort = gm.active ? gm.portS : gm.portC;
        String localIp = sip.getLocalIp();
        String ownUri = sip.getOwnNumber();
        String contactUser = sip.getContactUser();

        StringBuilder sb = new StringBuilder();
        sb.append(method).append(' ').append(uri).append(" SIP/2.0\r\n");
        sb.append("Via: SIP/2.0/UDP ").append(localIp).append(':').append(viaPort)
                .append(";branch=").append(branch).append(";rport\r\n");
        sb.append("Max-Forwards: 70\r\n");

        List<String> routes = (inDialog && !dialogRoutes.isEmpty()) ? dialogRoutes : sip.getServiceRoutes();
        for (String r : routes) {
            sb.append("Route: ").append(r).append("\r\n");
        }

        if (incoming && inDialog) {
            sb.append("From: ").append(localToHeader).append("\r\n");
            sb.append("To: ").append(remoteFromHeader).append("\r\n");
        } else {
            sb.append("From: <").append(ownUri).append(">;tag=").append(localTag).append("\r\n");
            sb.append("To: ").append((inDialog && !remoteToHeader.isEmpty()) ? remoteToHeader : ("<" + targetUri + ">")).append("\r\n");
        }
        sb.append("Call-ID: ").append(callId).append("\r\n");
        sb.append("CSeq: ").append(seq).append(' ').append(method).append("\r\n");

        if (!"ACK".equals(method) && !"CANCEL".equals(method)) {
            sb.append("Contact: <sip:").append(contactUser).append('@').append(localIp)
                    .append(':').append(gm.portS).append(">;+g.3gpp.icsi-ref=\"").append(MMTEL_ICSI).append("\"\r\n");
        }
        if ("INVITE".equals(method)) {
            sb.append("Allow: INVITE,ACK,CANCEL,BYE,PRACK,UPDATE,OPTIONS\r\n");
            sb.append("Accept: application/sdp\r\n");
            sb.append("P-Preferred-Service: ").append(MMTEL_SERVICE).append("\r\n");
            sb.append("Accept-Contact: *;+g.3gpp.icsi-ref=\"").append(MMTEL_ICSI).append("\"\r\n");
            sb.append("Supported: 100rel, sec-agree\r\n");
        } else if (!sip.getLastSecurityVerify().isEmpty()) {
            sb.append("Supported: sec-agree\r\n");
        }
        if (rackHeader != null && !rackHeader.isEmpty()) {
            sb.append("RAck: ").append(rackHeader).append("\r\n");
        }
        if (!sip.getLastSecurityVerify().isEmpty()) {
            sb.append("Require: sec-agree\r\n");
            sb.append("Proxy-Require: sec-agree\r\n");
            sb.append("Security-Verify: ").append(sip.getLastSecurityVerify()).append("\r\n");
        }
        sb.append("P-Preferred-Identity: <").append(ownUri).append(">\r\n");
        sb.append("P-Access-Network-Info: IEEE-802.11\r\n");
        if (body != null && body.length > 0) {
            sb.append("Content-Type: application/sdp\r\n");
            sb.append("Content-Length: ").append(body.length).append("\r\n\r\n");
            return IkeCrypto.concat(sb.toString().getBytes(StandardCharsets.UTF_8), body);
        }
        sb.append("Content-Length: 0\r\n\r\n");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private void sendReply(ImsSipClient.SipPacket req, int status, String reason,
                           byte[] body, boolean reliable100Rel) throws Exception {
        EspTunnel.GmSa gm = sip.getTunnel().getGmSa();
        StringBuilder sb = new StringBuilder();
        sb.append("SIP/2.0 ").append(status).append(' ').append(reason).append("\r\n");
        for (String v : req.allHeaders("via")) {
            sb.append("Via: ").append(v).append("\r\n");
        }
        sb.append("From: ").append(req.firstHeader("from")).append("\r\n");
        String toHdr = req.firstHeader("to");
        if (status > 100 && !toHdr.contains("tag=")) {
            toHdr = localToHeader.isEmpty() ? (toHdr + ";tag=" + localTag) : localToHeader;
        }
        sb.append("To: ").append(toHdr).append("\r\n");
        sb.append("Call-ID: ").append(req.firstHeader("call-id")).append("\r\n");
        sb.append("CSeq: ").append(req.firstHeader("cseq")).append("\r\n");
        if (status > 100 && status < 300) {
            for (String rr : req.allHeaders("record-route")) {
                sb.append("Record-Route: ").append(rr).append("\r\n");
            }
            sb.append("Contact: <sip:").append(sip.getContactUser()).append('@').append(sip.getLocalIp())
                    .append(':').append(gm.portS).append(">;+g.3gpp.icsi-ref=\"").append(MMTEL_ICSI).append("\"\r\n");
            sb.append("Allow: INVITE,ACK,CANCEL,BYE,PRACK,UPDATE,OPTIONS\r\n");
        }
        if (reliable100Rel) {
            sb.append("Require: 100rel\r\n");
            sb.append("RSeq: ").append(rseqCounter++).append("\r\n");
        }
        byte[] out;
        if (body != null && body.length > 0) {
            sb.append("Content-Type: application/sdp\r\n");
            sb.append("Content-Length: ").append(body.length).append("\r\n\r\n");
            out = IkeCrypto.concat(sb.toString().getBytes(StandardCharsets.UTF_8), body);
        } else {
            sb.append("Content-Length: 0\r\n\r\n");
            out = sb.toString().getBytes(StandardCharsets.UTF_8);
        }
        sip.sendGmResponse(out);
    }

    // ==================== Parsing Helpers ====================

    private static List<String> extractRecordRoutes(List<String> headers, boolean reverse) {
        List<String> routes = new ArrayList<>();
        for (String h : headers) {
            for (String part : h.split(",")) {
                String t = part.trim();
                if (!t.isEmpty()) routes.add(t);
            }
        }
        if (reverse) Collections.reverse(routes);
        return routes;
    }

    private static String extractUri(String header) {
        if (header == null || header.isEmpty()) return "";
        int l = header.indexOf('<');
        int r = header.indexOf('>');
        if (l >= 0 && r > l) return header.substring(l + 1, r).trim();
        return header.split(";", 2)[0].trim();
    }

    private static String extractDisplayNumber(String fromHdr) {
        String uri = extractUri(fromHdr);
        if (uri.startsWith("tel:")) {
            return uri.substring(4).split(";", 2)[0];
        }
        if (uri.startsWith("sip:") || uri.startsWith("sips:")) {
            String rest = uri.substring(uri.indexOf(':') + 1);
            int at = rest.indexOf('@');
            return at > 0 ? rest.substring(0, at) : rest;
        }
        return fromHdr.isEmpty() ? "未知号码" : fromHdr;
    }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x & 0xFF));
        return sb.toString();
    }
}
