package com.simtool.manager.vowifi;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.os.Build;
import android.os.Process;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Pure-Java 20ms RTP voice engine running directly over EspTunnel outer ESP UDP (no VpnService/lwIP).
 * Features:
 * - AMR-WB (16kHz), AMR-NB (8kHz) via Android MediaCodec + G.711 PCMU/PCMA fallback
 * - Sequence-ordered 80ms adaptive Jitter Buffer + smooth Packet Loss Concealment (PLC)
 * - Hardware AcousticEchoCanceler (AEC) & NoiseSuppressor (NS)
 * - Automatic dual-side 16-bit PCM WAV call recording
 */
public final class RtpAudioEngine implements AutoCloseable, EspTunnel.RtpDatagramListener {

    public static final int LOCAL_RTP_PORT = 49160;
    private static final int[] NB_RATES = {4750, 5150, 5900, 6700, 7400, 7950, 10200, 12200};
    private static final int[] WB_RATES = {6600, 8850, 12650, 14250, 15850, 18250, 19850, 23050, 23850};
    private static final int JITTER_PREBUFFER_FRAMES = 4; // 80ms pre-buffer for smooth cross-border audio
    private static final int JITTER_MAX_FRAMES = 12;      // 240ms max latency cap

    private final Context context;
    private final EspTunnel tunnel;
    private final IkeV2Client.Logger logger;
    private final AudioManager audioManager;
    private final boolean offerNb = AmrCodec.isSupported(false);
    private final boolean offerWb = AmrCodec.isSupported(true);
    private final long sdpSessionId = new SecureRandom().nextLong() & Long.MAX_VALUE;
    private final int ssrc = new SecureRandom().nextInt();

    // Sequence-ordered jitter buffer guarded by jitterLock
    private final Object jitterLock = new Object();
    private final TreeMap<Integer, byte[]> jitterBuffer = new TreeMap<>();
    private int nextPlaySeq = -1;
    private boolean jitterPrimed = false;

    private volatile String peerName = "";
    private volatile String remoteIp = "";
    private volatile int remotePort = 0;
    private volatile int payloadType = 0;
    private volatile int sampleRate = 8000;
    private volatile int frameSamples = 160;
    private volatile int amrBitrate = 12200;
    private volatile boolean useAmr = false;
    private volatile boolean amrWide = false;
    private volatile boolean amrAligned = true;
    private volatile boolean useAlaw = false;
    private volatile String negotiatedRtpmap = "";
    private volatile String negotiatedFmtp = "";

    private volatile boolean muted = false;
    private volatile boolean speaker = false;
    private volatile boolean running = false;
    private volatile boolean closed = false;
    private volatile boolean recording = false;
    private volatile String recordingFileName = "";

    private volatile long txPackets = 0;
    private volatile long rxPackets = 0;

    // In-band DTMF dual-tone queue (works across all carriers & codecs)
    private final Object dtmfLock = new Object();
    private double dtmfFreq1 = 0, dtmfFreq2 = 0;
    private int dtmfToneSamplesLeft = 0;
    private int dtmfPauseSamplesLeft = 0;
    private double dtmfPhase1 = 0, dtmfPhase2 = 0;

    private AudioFocusRequest focusRequest;
    private AudioRecord audioRecord;
    private AudioTrack audioTrack;
    private AcousticEchoCanceler aec;
    private NoiseSuppressor ns;
    private AmrCodec amrCodec;
    private CallRecorder recorder;
    private Thread txThread;
    private Thread rxThread;

    public RtpAudioEngine(Context context, EspTunnel tunnel, IkeV2Client.Logger logger) {
        this.context = context.getApplicationContext();
        this.tunnel = tunnel;
        this.logger = logger;
        this.audioManager = (AudioManager) this.context.getSystemService(Context.AUDIO_SERVICE);
    }

    public void setPeerName(String peerName) {
        this.peerName = peerName != null ? peerName : "";
    }

    public String buildSdpOffer() {
        String ip = tunnel.getLocalIp();
        StringBuilder sb = new StringBuilder();
        sb.append("v=0\r\n");
        sb.append("o=- ").append(sdpSessionId).append(" 1 IN IP4 ").append(ip).append("\r\n");
        sb.append("s=SIMTool\r\n");
        sb.append("c=IN IP4 ").append(ip).append("\r\n");
        sb.append("t=0 0\r\n");
        sb.append("m=audio ").append(LOCAL_RTP_PORT).append(" RTP/AVP ");
        if (offerWb) sb.append("97 99 ");
        if (offerNb) sb.append("96 98 ");
        sb.append("0 8\r\n");
        if (offerWb) {
            sb.append("a=rtpmap:97 AMR-WB/16000\r\n");
            sb.append("a=fmtp:97 octet-align=1;mode-set=0,1,2,3,4,5,6,7,8\r\n");
            sb.append("a=rtpmap:99 AMR-WB/16000\r\n");
            sb.append("a=fmtp:99 octet-align=0;mode-set=0,1,2,3,4,5,6,7,8\r\n");
        }
        if (offerNb) {
            sb.append("a=rtpmap:96 AMR/8000\r\n");
            sb.append("a=fmtp:96 octet-align=1;mode-set=0,1,2,3,4,5,6,7\r\n");
            sb.append("a=rtpmap:98 AMR/8000\r\n");
            sb.append("a=fmtp:98 octet-align=0;mode-set=0,1,2,3,4,5,6,7\r\n");
        }
        sb.append("a=rtpmap:0 PCMU/8000\r\n");
        sb.append("a=rtpmap:8 PCMA/8000\r\n");
        sb.append("a=ptime:20\r\n");
        sb.append("a=sendrecv\r\n");
        return sb.toString();
    }

    public synchronized void applyRemoteSdp(byte[] sdpBytes) throws IOException {
        if (sdpBytes == null || sdpBytes.length == 0) {
            throw new IOException("SDP 为空");
        }
        String text = new String(sdpBytes, StandardCharsets.US_ASCII);
        String host = "";
        int port = 0;
        List<String> formats = new ArrayList<>();
        Map<String, String> rtpmap = new HashMap<>();
        Map<String, String> fmtp = new HashMap<>();
        boolean inAudio = false;
        boolean seenMedia = false;

        for (String rawLine : text.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.startsWith("m=")) {
                inAudio = line.startsWith("m=audio ");
                seenMedia = true;
            }
            if (line.startsWith("c=IN IP4 ") && (!seenMedia || inAudio)) {
                String[] parts = line.split("\\s+");
                if (parts.length >= 3) host = parts[2].split("/", 2)[0];
            }
            if (line.startsWith("m=audio ")) {
                String[] parts = line.split("\\s+");
                if (parts.length >= 4) {
                    port = Integer.parseInt(parts[1]);
                    formats.clear();
                    for (int i = 3; i < parts.length; i++) formats.add(parts[i]);
                }
            }
            if (inAudio && line.startsWith("a=rtpmap:")) {
                String[] p = line.substring(9).split("\\s+", 2);
                if (p.length == 2) rtpmap.put(p[0], p[1]);
            }
            if (inAudio && line.startsWith("a=fmtp:")) {
                String[] p = line.substring(7).split("\\s+", 2);
                if (p.length == 2) fmtp.put(p[0], p[1]);
            }
        }
        if (host.isEmpty() || port <= 0) {
            throw new IOException("对端 SDP 缺少有效 IPv4/RTP 端口");
        }
        logger.log("  • 对端 SDP 编码: formats=" + formats + " rtpmap=" + rtpmap);

        int chosenPt = -1;
        boolean chosenAmr = false;
        boolean chosenWide = false;
        boolean chosenAligned = true;
        boolean chosenAlaw = false;
        int chosenRate = 8000;
        int chosenBitrate = 12200;
        String chosenMap = "";
        String chosenFmt = "";

        int bestRank = -1;
        for (String ptStr : formats) {
            int pt;
            try { pt = Integer.parseInt(ptStr); } catch (NumberFormatException ignored) { continue; }
            String map = rtpmap.getOrDefault(ptStr, "");
            String fmt = fmtp.getOrDefault(ptStr, "");
            String mapUp = map.toUpperCase(Locale.US);

            int rank = -1;
            boolean isAmr = false, isWide = false, isAligned = true, isAlaw = false;
            int rate = 8000, br = 12200;

            if (offerWb && mapUp.startsWith("AMR-WB/16000")) {
                if (fmt.contains("crc=1") || fmt.contains("robust-sorting=1") || fmt.contains("interleaving=")) continue;
                isAmr = true;
                isWide = true;
                isAligned = fmt.matches(".*(?:^|[;\\s]+)octet-align=1(?:[;\\s]|$).*");
                rate = 16000;
                br = selectAmrBitrate(fmt, true);
                rank = isAligned ? 40 : 35;
            } else if (offerNb && mapUp.startsWith("AMR/8000")) {
                if (fmt.contains("crc=1") || fmt.contains("robust-sorting=1") || fmt.contains("interleaving=")) continue;
                isAmr = true;
                isWide = false;
                isAligned = fmt.matches(".*(?:^|[;\\s]+)octet-align=1(?:[;\\s]|$).*");
                rate = 8000;
                br = selectAmrBitrate(fmt, false);
                rank = isAligned ? 30 : 25;
            } else if (pt == 0 || mapUp.startsWith("PCMU/8000")) {
                rank = 15;
                isAlaw = false;
                map = "PCMU/8000";
            } else if (pt == 8 || mapUp.startsWith("PCMA/8000")) {
                rank = 10;
                isAlaw = true;
                map = "PCMA/8000";
            }

            if (rank > bestRank) {
                bestRank = rank;
                chosenPt = pt;
                chosenAmr = isAmr;
                chosenWide = isWide;
                chosenAligned = isAligned;
                chosenAlaw = isAlaw;
                chosenRate = rate;
                chosenBitrate = br;
                chosenMap = map;
                chosenFmt = fmt;
            }
        }

        if (chosenPt < 0) {
            throw new IOException("未协商到支持的音频编码 (formats=" + formats + ")");
        }
        this.remoteIp = host;
        this.remotePort = port;
        this.payloadType = chosenPt;
        this.useAmr = chosenAmr;
        this.amrWide = chosenWide;
        this.amrAligned = chosenAligned;
        this.useAlaw = chosenAlaw;
        this.sampleRate = chosenRate;
        this.frameSamples = chosenRate / 50; // 20ms
        this.amrBitrate = chosenBitrate;
        this.negotiatedRtpmap = chosenMap;
        this.negotiatedFmtp = chosenFmt;

        logger.log(String.format(Locale.US,
                "  • RTP 媒体协商成功: %s (PT=%d) <-> %s:%d",
                getCodecLabel(), payloadType, remoteIp, remotePort));
    }

    public synchronized String buildSdpAnswer(byte[] offerSdp, QosPreconditions qos) throws IOException {
        applyRemoteSdp(offerSdp);
        String ip = tunnel.getLocalIp();
        StringBuilder sb = new StringBuilder();
        sb.append("v=0\r\n");
        sb.append("o=- ").append(sdpSessionId).append(" 1 IN IP4 ").append(ip).append("\r\n");
        sb.append("s=SIMTool\r\n");
        sb.append("c=IN IP4 ").append(ip).append("\r\n");
        sb.append("t=0 0\r\n");
        sb.append("m=audio ").append(LOCAL_RTP_PORT).append(" RTP/AVP ").append(payloadType).append("\r\n");
        if (!negotiatedRtpmap.isEmpty()) {
            sb.append("a=rtpmap:").append(payloadType).append(' ').append(negotiatedRtpmap).append("\r\n");
        }
        if (!negotiatedFmtp.isEmpty()) {
            sb.append("a=fmtp:").append(payloadType).append(' ').append(negotiatedFmtp).append("\r\n");
        }
        sb.append("a=ptime:20\r\n");
        sb.append("a=sendrecv\r\n");
        if (qos != null && qos.present) {
            sb.append(qos.answerAttributes(true));
        }
        return sb.toString();
    }

    public synchronized void start() throws IOException {
        if (closed || running) return;
        if (remoteIp.isEmpty() || remotePort <= 0) {
            throw new IOException("尚未协商对端 RTP 地址");
        }

        if (useAmr) {
            amrCodec = new AmrCodec(amrWide, amrBitrate);
        }

        if (audioManager != null) {
            if (Build.VERSION.SDK_INT >= 26) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build();
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                        .setAudioAttributes(attrs)
                        .build();
                audioManager.requestAudioFocus(focusRequest);
            }
            audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
            applyAudioRoute(speaker);
        }

        int minRec = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int recBuf = Math.max(minRec * 2, frameSamples * 2 * 6);
        audioRecord = new AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                recBuf);

        // Attach hardware echo cancellation & noise suppression when available
        try {
            int sessionId = audioRecord.getAudioSessionId();
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId);
                if (aec != null) aec.setEnabled(true);
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId);
                if (ns != null) ns.setEnabled(true);
            }
        } catch (Throwable ignored) {
        }

        int minPlay = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int playBuf = Math.max(minPlay * 2, frameSamples * 2 * 10);
        audioTrack = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                .setBufferSizeInBytes(playBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();

        // Start automatic dual-side call recording if enabled (default ON)
        if (CallRecorder.isAutoRecordEnabled(context)) {
            try {
                recorder = new CallRecorder(context, peerName, sampleRate);
                recording = true;
                recordingFileName = recorder.getFileName();
                logger.log("  ● 已自动开启通话录音: " + recordingFileName);
            } catch (Exception e) {
                logger.log("  ! 通话录音启动失败: " + e.getMessage());
            }
        }

        synchronized (jitterLock) {
            jitterBuffer.clear();
            nextPlaySeq = -1;
            jitterPrimed = false;
        }

        running = true;
        tunnel.registerRtpListener(LOCAL_RTP_PORT, this);
        audioRecord.startRecording();
        audioTrack.play();

        txThread = new Thread(this::txLoop, "ims-rtp-tx");
        txThread.setDaemon(true);
        txThread.start();

        rxThread = new Thread(this::rxLoop, "ims-rtp-rx");
        rxThread.setDaemon(true);
        rxThread.start();
        logger.log("  ✓ 语音通道已启动 (" + getCodecLabel() + ", 80ms JitterBuffer)");
    }

    @Override
    public void onRtpDatagram(String srcIp, int srcPort, int dstPort, byte[] payload) {
        if (!running || closed || payload == null || payload.length < 12) return;
        int v = (payload[0] >> 6) & 0x03;
        if (v != 2) return;
        int pt = payload[1] & 0x7F;
        if (pt != payloadType) return;
        int seq = ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF);

        synchronized (jitterLock) {
            if (nextPlaySeq < 0) {
                nextPlaySeq = seq;
            } else {
                int diff = seqDiff(seq, nextPlaySeq);
                if (diff < -2) {
                    // Too late (already played past this sequence)
                    return;
                }
                if (diff > 100 || diff < -100) {
                    // Remote SSRC/seq reset
                    jitterBuffer.clear();
                    nextPlaySeq = seq;
                    jitterPrimed = false;
                }
            }
            jitterBuffer.put(seq, payload);
            while (jitterBuffer.size() > JITTER_MAX_FRAMES) {
                int oldest = findOldestSeq();
                jitterBuffer.remove(oldest);
                if (seqDiff(nextPlaySeq, oldest) <= 0) {
                    nextPlaySeq = (oldest + 1) & 0xFFFF;
                }
            }
            if (!jitterPrimed && jitterBuffer.size() >= JITTER_PREBUFFER_FRAMES) {
                jitterPrimed = true;
            }
        }
    }

    private void txLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (Throwable ignored) {}
        short[] pcm = new short[frameSamples];
        int seq = new SecureRandom().nextInt(0xFFFF);
        long timestamp = new SecureRandom().nextInt() & 0xFFFFFFFFL;
        while (running && !closed) {
            try {
                int read = 0;
                while (read < pcm.length && running && !closed) {
                    int n = audioRecord.read(pcm, read, pcm.length - read);
                    if (n <= 0) break;
                    read += n;
                }
                if (read < pcm.length || !running || closed) continue;
                if (muted) {
                    Arrays.fill(pcm, (short) 0);
                }
                mixDtmfIfActive(pcm);
                CallRecorder rec = recorder;
                if (rec != null) {
                    rec.feedTx(pcm);
                }

                byte[] mediaPayload;
                if (useAmr && amrCodec != null) {
                    byte[] frame = amrCodec.encode(pcm);
                    mediaPayload = AmrPayload.packet(frame, amrWide, amrAligned);
                } else {
                    mediaPayload = new byte[pcm.length];
                    for (int i = 0; i < pcm.length; i++) {
                        mediaPayload[i] = useAlaw ? encodeAlaw(pcm[i]) : encodeUlaw(pcm[i]);
                    }
                }

                byte[] rtp = new byte[12 + mediaPayload.length];
                rtp[0] = (byte) 0x80; // V=2
                rtp[1] = (byte) (payloadType & 0x7F);
                rtp[2] = (byte) ((seq >> 8) & 0xFF);
                rtp[3] = (byte) (seq & 0xFF);
                rtp[4] = (byte) ((timestamp >> 24) & 0xFF);
                rtp[5] = (byte) ((timestamp >> 16) & 0xFF);
                rtp[6] = (byte) ((timestamp >> 8) & 0xFF);
                rtp[7] = (byte) (timestamp & 0xFF);
                rtp[8] = (byte) ((ssrc >> 24) & 0xFF);
                rtp[9] = (byte) ((ssrc >> 16) & 0xFF);
                rtp[10] = (byte) ((ssrc >> 8) & 0xFF);
                rtp[11] = (byte) (ssrc & 0xFF);
                System.arraycopy(mediaPayload, 0, rtp, 12, mediaPayload.length);

                tunnel.sendRtpPacket(remoteIp, LOCAL_RTP_PORT, remotePort, rtp);
                txPackets++;
                seq = (seq + 1) & 0xFFFF;
                timestamp = (timestamp + frameSamples) & 0xFFFFFFFFL;
            } catch (Exception e) {
                if (running && !closed) {
                    logger.log("  ! RTP 发送异常: " + e.getMessage());
                }
                break;
            }
        }
    }

    private void rxLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (Throwable ignored) {}
        short[] lastGoodPcm = new short[frameSamples];
        int consecutiveMisses = 0;
        long nextTickNs = System.nanoTime();

        while (running && !closed) {
            try {
                boolean primed;
                byte[] pkt = null;
                synchronized (jitterLock) {
                    primed = jitterPrimed;
                    if (primed && nextPlaySeq >= 0) {
                        pkt = jitterBuffer.remove(nextPlaySeq);
                        if (pkt == null && jitterBuffer.size() >= JITTER_PREBUFFER_FRAMES + 2) {
                            // Jump forward to oldest available packet if nextPlaySeq was permanently lost
                            int oldest = findOldestSeq();
                            if (seqDiff(oldest, nextPlaySeq) > 0) {
                                nextPlaySeq = oldest;
                                pkt = jitterBuffer.remove(nextPlaySeq);
                            }
                        }
                        if (pkt != null || !jitterBuffer.isEmpty() || consecutiveMisses < 5) {
                            nextPlaySeq = (nextPlaySeq + 1) & 0xFFFF;
                        }
                    }
                }

                if (!primed) {
                    Thread.sleep(10L);
                    nextTickNs = System.nanoTime();
                    continue;
                }

                short[] outPcm = null;
                if (pkt != null) {
                    outPcm = decodeRtpToPcm(pkt);
                    if (outPcm != null && outPcm.length > 0) {
                        rxPackets++;
                        consecutiveMisses = 0;
                        if (outPcm.length == lastGoodPcm.length) {
                            System.arraycopy(outPcm, 0, lastGoodPcm, 0, outPcm.length);
                        }
                    }
                }

                if (outPcm == null) {
                    // Smooth Packet Loss Concealment (fade-out instead of harsh click)
                    consecutiveMisses++;
                    outPcm = new short[frameSamples];
                    if (consecutiveMisses <= 5) {
                        for (int i = 0; i < frameSamples; i++) {
                            lastGoodPcm[i] = (short) (lastGoodPcm[i] * 0.6f);
                            outPcm[i] = lastGoodPcm[i];
                        }
                    } else {
                        Arrays.fill(lastGoodPcm, (short) 0);
                    }
                }

                audioTrack.write(outPcm, 0, outPcm.length, AudioTrack.WRITE_BLOCKING);
                CallRecorder rec = recorder;
                if (rec != null) {
                    rec.feedRxAndWrite(outPcm);
                }

                // Pace at exact 20ms intervals using monotonic nanoTime
                nextTickNs += 20_000_000L;
                long remainNs = nextTickNs - System.nanoTime();
                if (remainNs > 1_000_000L) {
                    Thread.sleep(remainNs / 1_000_000L, (int) (remainNs % 1_000_000L));
                } else if (remainNs < -60_000_000L) {
                    nextTickNs = System.nanoTime();
                }
            } catch (InterruptedException e) {
                break;
            } catch (Exception ignored) {
            }
        }
    }

    private short[] decodeRtpToPcm(byte[] pkt) {
        try {
            int cc = pkt[0] & 0x0F;
            boolean hasExt = (pkt[0] & 0x10) != 0;
            boolean hasPad = (pkt[0] & 0x20) != 0;
            int off = 12 + cc * 4;
            if (hasExt) {
                if (off + 4 > pkt.length) return null;
                int extWords = ((pkt[off + 2] & 0xFF) << 8) | (pkt[off + 3] & 0xFF);
                off += 4 + extWords * 4;
            }
            int end = pkt.length;
            if (hasPad && end > off) {
                end -= (pkt[end - 1] & 0xFF);
            }
            if (off >= end) return null;

            if (useAmr && amrCodec != null) {
                byte[] payload = Arrays.copyOfRange(pkt, off, end);
                List<byte[]> frames = AmrPayload.frames(payload, amrWide, amrAligned);
                if (frames.isEmpty()) return null;
                if (frames.size() == 1) {
                    return amrCodec.decode(frames.get(0));
                }
                List<short[]> decoded = new ArrayList<>(frames.size());
                int total = 0;
                for (byte[] f : frames) {
                    short[] s = amrCodec.decode(f);
                    decoded.add(s);
                    total += s.length;
                }
                short[] merged = new short[total];
                int pos = 0;
                for (short[] s : decoded) {
                    System.arraycopy(s, 0, merged, pos, s.length);
                    pos += s.length;
                }
                return merged;
            }
            short[] pcm = new short[end - off];
            for (int i = 0; i < pcm.length; i++) {
                pcm[i] = useAlaw ? decodeAlaw(pkt[off + i]) : decodeUlaw(pkt[off + i]);
            }
            return pcm;
        } catch (Exception ignored) {
            return null;
        }
    }

    private int findOldestSeq() {
        int oldest = -1;
        for (int s : jitterBuffer.keySet()) {
            if (oldest < 0 || seqDiff(s, oldest) < 0) {
                oldest = s;
            }
        }
        return oldest;
    }

    private static int seqDiff(int a, int b) {
        return (short) ((a - b) & 0xFFFF);
    }

    public void setMuted(boolean muted) {
        this.muted = muted;
    }

    public boolean isMuted() {
        return muted;
    }

    public void setSpeaker(boolean speaker) {
        this.speaker = speaker;
        applyAudioRoute(speaker);
    }

    private void applyAudioRoute(boolean useSpeaker) {
        if (audioManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                int targetType = useSpeaker
                        ? AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                        : AudioDeviceInfo.TYPE_BUILTIN_EARPIECE;
                for (AudioDeviceInfo dev : audioManager.getAvailableCommunicationDevices()) {
                    if (dev.getType() == targetType) {
                        audioManager.setCommunicationDevice(dev);
                        return;
                    }
                }
            }
            audioManager.setSpeakerphoneOn(useSpeaker);
        } catch (Exception ignored) {
        }
    }

    public void queueDtmf(char digit) {
        double f1, f2;
        switch (digit) {
            case '1': f1 = 697; f2 = 1209; break;
            case '2': f1 = 697; f2 = 1336; break;
            case '3': f1 = 697; f2 = 1477; break;
            case '4': f1 = 770; f2 = 1209; break;
            case '5': f1 = 770; f2 = 1336; break;
            case '6': f1 = 770; f2 = 1477; break;
            case '7': f1 = 852; f2 = 1209; break;
            case '8': f1 = 852; f2 = 1336; break;
            case '9': f1 = 852; f2 = 1477; break;
            case '*': f1 = 941; f2 = 1209; break;
            case '0': f1 = 941; f2 = 1336; break;
            case '#': f1 = 941; f2 = 1477; break;
            default: return;
        }
        synchronized (dtmfLock) {
            dtmfFreq1 = f1;
            dtmfFreq2 = f2;
            dtmfPhase1 = 0;
            dtmfPhase2 = 0;
            dtmfToneSamplesLeft = (sampleRate * 140) / 1000;  // 140ms tone
            dtmfPauseSamplesLeft = (sampleRate * 40) / 1000;  // 40ms gap
        }
    }

    private void mixDtmfIfActive(short[] pcm) {
        synchronized (dtmfLock) {
            if (dtmfToneSamplesLeft <= 0 && dtmfPauseSamplesLeft <= 0) return;
            double step1 = 2.0 * Math.PI * dtmfFreq1 / sampleRate;
            double step2 = 2.0 * Math.PI * dtmfFreq2 / sampleRate;
            for (int i = 0; i < pcm.length; i++) {
                if (dtmfToneSamplesLeft > 0) {
                    double tone = (Math.sin(dtmfPhase1) + Math.sin(dtmfPhase2)) * 6000.0;
                    dtmfPhase1 += step1;
                    dtmfPhase2 += step2;
                    pcm[i] = (short) Math.max(-32768, Math.min(32767, (int) tone));
                    dtmfToneSamplesLeft--;
                } else if (dtmfPauseSamplesLeft > 0) {
                    pcm[i] = 0;
                    dtmfPauseSamplesLeft--;
                }
            }
        }
    }

    public boolean isSpeaker() {
        return speaker;
    }

    public boolean isRecording() {
        return recording;
    }

    public String getRecordingFileName() {
        return recordingFileName;
    }

    public String getCodecLabel() {
        if (useAmr) {
            return (amrWide ? "AMR-WB 16kHz" : "AMR-NB 8kHz") + (amrAligned ? " OA" : " BE");
        }
        return useAlaw ? "G.711 PCMA" : "G.711 PCMU";
    }

    public String getStatsText() {
        return "TX " + txPackets + " / RX " + rxPackets;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        running = false;
        recording = false;
        tunnel.unregisterRtpListener();
        if (audioRecord != null) {
            try { audioRecord.stop(); } catch (Exception ignored) {}
        }
        if (audioTrack != null) {
            try { audioTrack.stop(); } catch (Exception ignored) {}
        }
        Thread cur = Thread.currentThread();
        if (txThread != null && txThread != cur) {
            txThread.interrupt();
            try { txThread.join(600); } catch (InterruptedException ignored) {}
        }
        if (rxThread != null && rxThread != cur) {
            rxThread.interrupt();
            try { rxThread.join(600); } catch (InterruptedException ignored) {}
        }
        if (recorder != null) {
            recorder.stopAndFinalize();
            logger.log("  ✓ 通话录音已保存: " + recordingFileName);
            recorder = null;
        }
        if (aec != null) {
            try { aec.release(); } catch (Exception ignored) {}
            aec = null;
        }
        if (ns != null) {
            try { ns.release(); } catch (Exception ignored) {}
            ns = null;
        }
        if (audioRecord != null) {
            try { audioRecord.release(); } catch (Exception ignored) {}
            audioRecord = null;
        }
        if (audioTrack != null) {
            try { audioTrack.release(); } catch (Exception ignored) {}
            audioTrack = null;
        }
        if (amrCodec != null) {
            try { amrCodec.close(); } catch (Exception ignored) {}
            amrCodec = null;
        }
        synchronized (jitterLock) {
            jitterBuffer.clear();
        }
        if (audioManager != null) {
            try {
                if (Build.VERSION.SDK_INT >= 31) {
                    audioManager.clearCommunicationDevice();
                } else {
                    audioManager.setSpeakerphoneOn(false);
                }
                audioManager.setMode(AudioManager.MODE_NORMAL);
                if (Build.VERSION.SDK_INT >= 26 && focusRequest != null) {
                    audioManager.abandonAudioFocusRequest(focusRequest);
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static int selectAmrBitrate(String fmtp, boolean wide) {
        int[] rates = wide ? WB_RATES : NB_RATES;
        int best = rates[rates.length - 1];
        if (fmtp == null || fmtp.isEmpty()) return best;
        for (String part : fmtp.split(";")) {
            String t = part.trim().toLowerCase(Locale.US);
            if (t.startsWith("mode-set=")) {
                int maxIdx = -1;
                for (String tok : t.substring(9).split(",")) {
                    try {
                        int idx = Integer.parseInt(tok.trim());
                        if (idx >= 0 && idx < rates.length && idx > maxIdx) maxIdx = idx;
                    } catch (NumberFormatException ignored) {}
                }
                if (maxIdx >= 0) return rates[maxIdx];
            }
        }
        return best;
    }

    private static byte encodeUlaw(short sample) {
        int val = sample;
        int sign = val < 0 ? 0x80 : 0;
        if (val < 0) val = -val;
        val = Math.min(32635, val) + 132;
        int exp = 7;
        for (int mask = 0x4000; exp > 0 && (val & mask) == 0; mask >>= 1) exp--;
        return (byte) ~(sign | (exp << 4) | ((val >> (exp + 3)) & 0x0F));
    }

    private static short decodeUlaw(byte u) {
        int val = (~u) & 0xFF;
        int pcm = ((val & 0x0F) << 3) + 132;
        pcm <<= (val >> 4) & 7;
        return (short) ((val & 0x80) != 0 ? (132 - pcm) : (pcm - 132));
    }

    private static byte encodeAlaw(short sample) {
        int val = sample;
        int mask = val >= 0 ? 0xD5 : 0x55;
        if (val < 0) val = -val - 1;
        int seg = 0;
        for (int lim = 255; val > lim && seg < 7; lim = (lim << 1) | 1) seg++;
        return (byte) (((seg << 4) | ((val >> (seg == 0 ? 4 : seg + 3)) & 0x0F)) ^ mask);
    }

    private static short decodeAlaw(byte a) {
        int val = (a ^ 0x55) & 0xFF;
        int seg = (val >> 4) & 7;
        int pcm = (val & 0x0F) << 4;
        pcm += (seg == 0) ? 8 : 264;
        if (seg > 1) pcm <<= (seg - 1);
        return (short) ((val & 0x80) != 0 ? pcm : -pcm);
    }
}
