package com.simtool.manager.vowifi;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-userland RFC 4303 Tunnel-Mode ESP (ePDG outer tunnel) + IPv4/UDP +
 * 3GPP TS 33.203 Transport-Mode ESP (Gm SIP protection).
 */
public final class EspTunnel {

    public interface SipDatagramListener {
        void onSipDatagram(String srcIp, int srcPort, int dstPort, byte[] payload, boolean gmProtected);
        void onTunnelClosed(String reason);
    }

    public interface RtpDatagramListener {
        void onRtpDatagram(String srcIp, int srcPort, int dstPort, byte[] payload);
    }

    public static final class GmSa {
        public volatile boolean active = false;
        public final byte[] spiC; // client incoming SPI (4B)
        public final byte[] spiS; // client incoming SPI for server-initiated requests (4B)
        public final int portC = 5062;
        public final int portS = 5064;
        public byte[] srvSpiC = new byte[4]; // server SPI for responses
        public byte[] srvSpiS = new byte[4]; // server SPI for requests
        public int srvPortC = 5060;
        public int srvPortS = 5060;
        public byte[] ck = new byte[16];
        public byte[] ik = new byte[16];
        public boolean useAes = false;
        public boolean useSha1 = true;
        public final AtomicInteger seqOutClient = new AtomicInteger(1);
        public final AtomicInteger seqOutServer = new AtomicInteger(1);

        public GmSa() {
            this.spiC = IkeCrypto.randomBytes(4);
            this.spiS = IkeCrypto.randomBytes(4);
            // Clear MSB and keep non-zero so 32-bit SPI parsing never triggers signed overflow
            this.spiC[0] = (byte) ((this.spiC[0] & 0x3F) | 0x10);
            this.spiS[0] = (byte) ((this.spiS[0] & 0x3F) | 0x10);
        }

        /** TS 33.203: HMAC-SHA-1-96 uses 128-bit IK zero-padded to 160 bits (20 bytes). */
        public byte[] effectiveIk() {
            return useSha1 ? Arrays.copyOf(ik, 20) : Arrays.copyOf(ik, 16);
        }
    }

    private final IkeV2Client.IkeSession session;
    private final IkeV2Client.Logger logger;
    private final SipDatagramListener listener;
    private final byte[] localIpv4;
    private final AtomicInteger outerSeqOut = new AtomicInteger(1);
    private final AtomicInteger ipIdGen = new AtomicInteger(100);
    private final GmSa gmSa = new GmSa();
    private final Object txLock = new Object();

    private volatile int activeRtpPort = -1;
    private volatile RtpDatagramListener rtpListener;
    private volatile boolean running = false;
    private Thread recvThread;
    private Thread keepaliveThread;

    public EspTunnel(IkeV2Client.IkeSession session, IkeV2Client.Logger logger,
                     SipDatagramListener listener) throws IOException {
        this.session = session;
        this.logger = logger;
        this.listener = listener;
        if (session.tunnelResult.assignedIp4.isEmpty()) {
            throw new IOException("ePDG 未分配隧道 IPv4 地址");
        }
        InetAddress addr = InetAddress.getByName(session.tunnelResult.assignedIp4.get(0));
        if (!(addr instanceof Inet4Address)) {
            throw new IOException("仅支持 IPv4 隧道地址: " + addr.getHostAddress());
        }
        this.localIpv4 = addr.getAddress();
    }

    public GmSa getGmSa() {
        return gmSa;
    }

    public String getLocalIp() {
        return session.tunnelResult.assignedIp4.get(0);
    }

    public void start() {
        running = true;
        recvThread = new Thread(this::recvLoop, "epdg-esp-recv");
        recvThread.setDaemon(true);
        recvThread.start();

        keepaliveThread = new Thread(this::keepaliveLoop, "epdg-natt-ka");
        keepaliveThread.setDaemon(true);
        keepaliveThread.start();
    }

    public void stop() {
        running = false;
        session.closeAndDelete();
        if (recvThread != null) recvThread.interrupt();
        if (keepaliveThread != null) keepaliveThread.interrupt();
    }

    public void registerRtpListener(int localPort, RtpDatagramListener listener) {
        this.activeRtpPort = localPort;
        this.rtpListener = listener;
    }

    public void unregisterRtpListener() {
        this.activeRtpPort = -1;
        this.rtpListener = null;
    }

    public void sendRtpPacket(String dstIp, int srcPort, int dstPort, byte[] rtpPayload) throws Exception {
        byte[] dst = InetAddress.getByName(dstIp).getAddress();
        byte[] udp = buildUdpSegment(localIpv4, dst, srcPort, dstPort, rtpPayload);
        byte[] ipv4 = buildIpv4Packet(localIpv4, dst, 17, udp);
        sendInnerIpv4(ipv4);
    }

    public void sendSipPlain(String dstIp, int srcPort, int dstPort, byte[] sipPayload) throws Exception {
        byte[] dst = InetAddress.getByName(dstIp).getAddress();
        byte[] udp = buildUdpSegment(localIpv4, dst, srcPort, dstPort, sipPayload);
        byte[] ipv4 = buildIpv4Packet(localIpv4, dst, 17, udp);
        sendInnerIpv4(ipv4);
    }

    public void sendSipGmProtected(String dstIp, int srcPort, int dstPort,
                                   byte[] dstSpi, byte[] sipPayload) throws Exception {
        byte[] dst = InetAddress.getByName(dstIp).getAddress();
        byte[] udp = buildUdpSegment(localIpv4, dst, srcPort, dstPort, sipPayload);

        int seq = matchesSpi(dstSpi, 0, gmSa.srvSpiS)
                ? gmSa.seqOutClient.getAndIncrement()
                : gmSa.seqOutServer.getAndIncrement();
        byte[] esp = buildEspPacket(
                dstSpi, seq, udp, 17, // nextHeader = UDP(17)
                gmSa.useAes ? gmSa.ck : null,
                gmSa.effectiveIk(),
                gmSa.useSha1 ? IkeCrypto.AUTH_HMAC_SHA1_96 : -1,
                true);
        byte[] ipv4 = buildIpv4Packet(localIpv4, dst, 50, esp);
        logger.log(String.format(Locale.US,
                "  • 发送 Gm ESP -> %s:%d (srcPort=%d, SPI=%s, seq=%d, ealg=%s, alg=%s, sip=%dB, esp=%dB, innerIp=%dB)",
                dstIp, dstPort, srcPort, hex(dstSpi), seq,
                gmSa.useAes ? "aes-cbc" : "null", gmSa.useSha1 ? "sha1" : "md5",
                sipPayload.length, esp.length, ipv4.length));
        sendInnerIpv4(ipv4);
    }

    private void sendInnerIpv4(byte[] innerIpv4) throws Exception {
        synchronized (txLock) {
            int seq = outerSeqOut.getAndIncrement();
            byte[] outerEsp = buildEspPacket(
                    session.childSpiOut, seq, innerIpv4, 4, // nextHeader = IP-in-IP(4)
                    session.espKeys.ei, session.espKeys.ai, session.childIntegAlg, false);
            DatagramPacket pkt = new DatagramPacket(outerEsp, outerEsp.length, session.epdgAddr, 4500);
            session.socket.send(pkt);
        }
    }

    private void keepaliveLoop() {
        byte[] ka = new byte[]{(byte) 0xFF};
        while (running) {
            try {
                Thread.sleep(20000);
                if (!running) break;
                session.socket.send(new DatagramPacket(ka, 1, session.epdgAddr, 4500));
            } catch (InterruptedException e) {
                break;
            } catch (Exception ignored) {
            }
        }
    }

    private void recvLoop() {
        try {
            session.socket.setSoTimeout(5000);
        } catch (Exception ignored) {
        }
        byte[] buf = new byte[8192];
        while (running) {
            try {
                DatagramPacket in = new DatagramPacket(buf, buf.length);
                session.socket.receive(in);
                int len = in.getLength();
                if (len < 8) continue;

                // Non-ESP marker (0x00000000) -> IKEv2 message (e.g. DPD INFORMATIONAL)
                if (buf[0] == 0 && buf[1] == 0 && buf[2] == 0 && buf[3] == 0) {
                    if (len >= 32) {
                        handleIncomingIke(Arrays.copyOfRange(buf, 4, len));
                    }
                    continue;
                }

                // Check outer Child SA SPI_in
                if (len >= 8 + 16 && matchesSpi(buf, 0, session.childSpiIn)) {
                    byte[] rawEsp = Arrays.copyOf(buf, len);
                    DecryptedEsp inner = parseAndDecryptEsp(
                            rawEsp, session.espKeys.er, session.espKeys.ar,
                            session.childIntegAlg, false);
                    if (inner.nextHeader == 4) {
                        handleInnerIpv4(inner.payload);
                    }
                }
            } catch (SocketTimeoutException ignored) {
            } catch (Exception e) {
                if (running) {
                    logger.log("  ! ESP 收包异常: " + e.getMessage());
                }
            }
        }
        listener.onTunnelClosed("ESP 隧道已停止");
    }

    private void handleIncomingIke(byte[] ikeBytes) {
        try {
            if (ikeBytes.length < 28) return;
            int exchangeType = ikeBytes[18] & 0xFF;
            int flags = ikeBytes[19] & 0xFF;
            int msgId = ByteBuffer.wrap(ikeBytes, 20, 4).getInt();
            // Responder-initiated DPD INFORMATIONAL request (flag 0x20 set by server, not response)
            if (exchangeType == 37 && (flags & 0x08) == 0) {
                byte[] resp = session.buildEmptyInformationalResponse(msgId);
                byte[] wire = IkeCrypto.concat(new byte[4], resp);
                session.socket.send(new DatagramPacket(wire, wire.length, session.epdgAddr, 4500));
            }
        } catch (Exception e) {
            logger.log("  ! IKE DPD 响应失败: " + e.getMessage());
        }
    }

    private void handleInnerIpv4(byte[] ip) {
        try {
            if (ip.length < 20 || ((ip[0] >> 4) & 0x0F) != 4) return;
            int ihl = (ip[0] & 0x0F) * 4;
            int totalLen = ((ip[2] & 0xFF) << 8) | (ip[3] & 0xFF);
            if (ihl < 20 || totalLen > ip.length || totalLen < ihl) return;
            int proto = ip[9] & 0xFF;
            String srcIp = InetAddress.getByAddress(Arrays.copyOfRange(ip, 12, 16)).getHostAddress();

            if (proto == 1) {
                if (totalLen >= ihl + 4) {
                    int icmpType = ip[ihl] & 0xFF;
                    int icmpCode = ip[ihl + 1] & 0xFF;
                    logger.log(String.format(Locale.US,
                            "  • 收到内层 ICMP from=%s type=%d code=%d len=%d",
                            srcIp, icmpType, icmpCode, totalLen));
                }
            } else if (proto == 17) {
                if (totalLen >= ihl + 8) {
                    int srcPort = ((ip[ihl] & 0xFF) << 8) | (ip[ihl + 1] & 0xFF);
                    int dstPort = ((ip[ihl + 2] & 0xFF) << 8) | (ip[ihl + 3] & 0xFF);
                    int udpLen = ((ip[ihl + 4] & 0xFF) << 8) | (ip[ihl + 5] & 0xFF);
                    RtpDatagramListener rtp = rtpListener;
                    if (activeRtpPort > 0 && dstPort == activeRtpPort && rtp != null) {
                        int payloadEnd = Math.min(totalLen, ihl + udpLen);
                        if (payloadEnd > ihl + 8) {
                            byte[] rtpBytes = Arrays.copyOfRange(ip, ihl + 8, payloadEnd);
                            rtp.onRtpDatagram(srcIp, srcPort, dstPort, rtpBytes);
                        }
                        return;
                    }
                    if (activeRtpPort > 0 && dstPort == activeRtpPort + 1) {
                        return; // Silently drop RTCP so it doesn't pollute SIP logs
                    }
                    if (dstPort == RtpAudioEngine.LOCAL_RTP_PORT || dstPort == RtpAudioEngine.LOCAL_RTP_PORT + 1) {
                        return; // Silently ignore trailing RTP/RTCP packets right after call hangup
                    }
                    logger.log(String.format(Locale.US,
                            "  • 收到内层 UDP %s:%d -> :%d len=%d",
                            srcIp, srcPort, dstPort, totalLen - ihl - 8));
                }
                dispatchUdp(srcIp, ip, ihl, totalLen, false);
            } else if (proto == 50 && totalLen >= ihl + 8) {
                byte[] esp = Arrays.copyOfRange(ip, ihl, totalLen);
                String inSpi = String.format(Locale.US, "%02X%02X%02X%02X",
                        esp[0] & 0xFF, esp[1] & 0xFF, esp[2] & 0xFF, esp[3] & 0xFF);
                if (!gmSa.active) {
                    logger.log("  ! 收到内层 ESP (SPI=" + inSpi + ", len=" + esp.length + ") 但 Gm SA 未激活");
                } else if (matchesSpi(esp, 0, gmSa.spiC) || matchesSpi(esp, 0, gmSa.spiS)) {
                    logger.log("  • 收到内层 Gm ESP (SPI=" + inSpi + ", len=" + esp.length + ")");
                    DecryptedEsp inner = parseAndDecryptEsp(
                            esp,
                            gmSa.useAes ? gmSa.ck : null,
                            gmSa.effectiveIk(),
                            gmSa.useSha1 ? IkeCrypto.AUTH_HMAC_SHA1_96 : -1,
                            true);
                    if (inner.nextHeader == 17) {
                        dispatchUdp(srcIp, inner.payload, 0, inner.payload.length, true);
                    } else {
                        logger.log("  ! Gm ESP 解密后非 UDP nextHeader=" + inner.nextHeader);
                    }
                } else {
                    logger.log("  ! 内层 Gm ESP SPI 不匹配: 收到=" + inSpi);
                }
            } else {
                logger.log("  • 收到其他内层 IP proto=" + proto + " from=" + srcIp + " len=" + totalLen);
            }
        } catch (Exception e) {
            logger.log("  ! 内层 IP 解包失败: " + e.getMessage());
        }
    }

    private void dispatchUdp(String srcIp, byte[] buf, int off, int end, boolean gmProtected) {
        if (off + 8 > end) return;
        int srcPort = ((buf[off] & 0xFF) << 8) | (buf[off + 1] & 0xFF);
        int dstPort = ((buf[off + 2] & 0xFF) << 8) | (buf[off + 3] & 0xFF);
        int udpLen = ((buf[off + 4] & 0xFF) << 8) | (buf[off + 5] & 0xFF);
        int payloadEnd = Math.min(end, off + udpLen);
        if (payloadEnd < off + 8) return;
        byte[] payload = Arrays.copyOfRange(buf, off + 8, payloadEnd);
        listener.onSipDatagram(srcIp, srcPort, dstPort, payload, gmProtected);
    }

    // ==================== ESP & IP/UDP Builders ====================

    private static final class DecryptedEsp {
        final int nextHeader;
        final byte[] payload;

        DecryptedEsp(int nextHeader, byte[] payload) {
            this.nextHeader = nextHeader;
            this.payload = payload;
        }
    }

    private static byte[] buildEspPacket(byte[] spi, int seq, byte[] payload, int nextHeader,
                                         byte[] encrKey, byte[] authKey, int integAlg,
                                         boolean allowMd5Fallback) throws Exception {
        int blockSize = (encrKey != null) ? 16 : 4;
        int rem = (payload.length + 2) % blockSize;
        int padLen = (rem == 0) ? 0 : (blockSize - rem);
        byte[] plain = new byte[payload.length + padLen + 2];
        System.arraycopy(payload, 0, plain, 0, payload.length);
        for (int i = 0; i < padLen; i++) {
            plain[payload.length + i] = (byte) (i + 1);
        }
        plain[payload.length + padLen] = (byte) padLen;
        plain[payload.length + padLen + 1] = (byte) nextHeader;

        byte[] ivAndCipher;
        if (encrKey != null) {
            byte[] iv = IkeCrypto.randomBytes(16);
            byte[] enc = IkeCrypto.aesCbcEncrypt(encrKey, iv, plain);
            ivAndCipher = IkeCrypto.concat(iv, enc);
        } else {
            ivAndCipher = plain;
        }

        ByteBuffer preIcv = ByteBuffer.allocate(8 + ivAndCipher.length);
        preIcv.put(spi);
        preIcv.putInt(seq);
        preIcv.put(ivAndCipher);
        byte[] preBytes = preIcv.array();

        byte[] icv;
        if (integAlg == IkeCrypto.AUTH_HMAC_SHA2_256_128 || integAlg == IkeCrypto.AUTH_HMAC_SHA1_96) {
            icv = IkeCrypto.computeIcv(integAlg, authKey, preBytes);
        } else if (allowMd5Fallback) {
            icv = Arrays.copyOf(IkeCrypto.hmacMd5(authKey, preBytes), 12);
        } else {
            throw new IllegalArgumentException("Unsupported ESP integAlg=" + integAlg);
        }
        return IkeCrypto.concat(preBytes, icv);
    }

    private static DecryptedEsp parseAndDecryptEsp(byte[] esp, byte[] encrKey, byte[] authKey,
                                                    int integAlg, boolean allowMd5Fallback) throws Exception {
        int icvLen = (integAlg == IkeCrypto.AUTH_HMAC_SHA2_256_128) ? 16 : 12;
        if (esp.length < 8 + icvLen + 4) {
            throw new IOException("ESP too short: " + esp.length);
        }
        byte[] preIcv = Arrays.copyOfRange(esp, 0, esp.length - icvLen);
        byte[] actualIcv = Arrays.copyOfRange(esp, esp.length - icvLen, esp.length);
        byte[] expectedIcv;
        if (integAlg == IkeCrypto.AUTH_HMAC_SHA2_256_128 || integAlg == IkeCrypto.AUTH_HMAC_SHA1_96) {
            expectedIcv = IkeCrypto.computeIcv(integAlg, authKey, preIcv);
        } else if (allowMd5Fallback) {
            expectedIcv = Arrays.copyOf(IkeCrypto.hmacMd5(authKey, preIcv), 12);
        } else {
            throw new IllegalArgumentException("Unsupported ESP integAlg=" + integAlg);
        }
        if (!Arrays.equals(actualIcv, expectedIcv)) {
            throw new SecurityException("ESP ICV mismatch");
        }

        byte[] plain;
        if (encrKey != null) {
            byte[] iv = Arrays.copyOfRange(preIcv, 8, 24);
            byte[] cipher = Arrays.copyOfRange(preIcv, 24, preIcv.length);
            plain = IkeCrypto.aesCbcDecrypt(encrKey, iv, cipher);
        } else {
            plain = Arrays.copyOfRange(preIcv, 8, preIcv.length);
        }
        if (plain.length < 2) throw new IOException("ESP plain too short");
        int padLen = plain[plain.length - 2] & 0xFF;
        int nextHeader = plain[plain.length - 1] & 0xFF;
        int dataLen = plain.length - 2 - padLen;
        if (dataLen < 0) throw new IOException("Invalid ESP padLen=" + padLen);
        return new DecryptedEsp(nextHeader, Arrays.copyOf(plain, dataLen));
    }

    private byte[] buildIpv4Packet(byte[] srcIp, byte[] dstIp, int proto, byte[] payload) {
        int totalLen = 20 + payload.length;
        ByteBuffer bb = ByteBuffer.allocate(totalLen);
        bb.put((byte) 0x45); // Version=4, IHL=5
        bb.put((byte) 0x00);
        bb.putShort((short) totalLen);
        bb.putShort((short) (ipIdGen.getAndIncrement() & 0xFFFF));
        bb.putShort((short) 0x0000); // Allow fragmentation for larger IMS packets
        bb.put((byte) 64); // TTL
        bb.put((byte) proto);
        bb.putShort((short) 0); // Checksum placeholder
        bb.put(srcIp);
        bb.put(dstIp);
        bb.put(payload);
        byte[] pkt = bb.array();
        int csum = onesComplementChecksum(pkt, 0, 20);
        pkt[10] = (byte) ((csum >> 8) & 0xFF);
        pkt[11] = (byte) (csum & 0xFF);
        return pkt;
    }

    private static byte[] buildUdpSegment(byte[] srcIp, byte[] dstIp, int srcPort, int dstPort, byte[] data) {
        int udpLen = 8 + data.length;
        ByteBuffer udp = ByteBuffer.allocate(udpLen);
        udp.putShort((short) srcPort);
        udp.putShort((short) dstPort);
        udp.putShort((short) udpLen);
        udp.putShort((short) 0);
        udp.put(data);
        byte[] udpBytes = udp.array();

        // UDP pseudo-header + segment checksum
        ByteBuffer pseudo = ByteBuffer.allocate(12 + udpLen);
        pseudo.put(srcIp);
        pseudo.put(dstIp);
        pseudo.put((byte) 0);
        pseudo.put((byte) 17);
        pseudo.putShort((short) udpLen);
        pseudo.put(udpBytes);
        int csum = onesComplementChecksum(pseudo.array(), 0, 12 + udpLen);
        if (csum == 0) csum = 0xFFFF;
        udpBytes[6] = (byte) ((csum >> 8) & 0xFF);
        udpBytes[7] = (byte) (csum & 0xFF);
        return udpBytes;
    }

    private static int onesComplementChecksum(byte[] buf, int off, int len) {
        long sum = 0;
        int i = off;
        while (len > 1) {
            sum += ((buf[i] & 0xFF) << 8) | (buf[i + 1] & 0xFF);
            i += 2;
            len -= 2;
        }
        if (len > 0) {
            sum += (buf[i] & 0xFF) << 8;
        }
        while ((sum >> 16) != 0) {
            sum = (sum & 0xFFFF) + (sum >> 16);
        }
        return (int) (~sum & 0xFFFF);
    }

    private static boolean matchesSpi(byte[] buf, int off, byte[] spi) {
        return buf[off] == spi[0] && buf[off + 1] == spi[1]
                && buf[off + 2] == spi[2] && buf[off + 3] == spi[3];
    }

    public static String spiToUnsignedDecimal(byte[] spi) {
        long val = ((spi[0] & 0xFFL) << 24)
                | ((spi[1] & 0xFFL) << 16)
                | ((spi[2] & 0xFFL) << 8)
                | (spi[3] & 0xFFL);
        return Long.toString(val);
    }

    public static byte[] unsignedDecimalToSpi(String dec) {
        long val = Long.parseLong(dec.trim());
        return new byte[]{
                (byte) ((val >> 24) & 0xFF),
                (byte) ((val >> 16) & 0xFF),
                (byte) ((val >> 8) & 0xFF),
                (byte) (val & 0xFF)
        };
    }

    public static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte value : b) {
            sb.append(String.format(Locale.US, "%02X", value & 0xFF));
        }
        return sb.toString();
    }
}
