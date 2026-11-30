package com.simtool.manager.vowifi;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-userland 3GPP TS 24.302 / RFC 7296 IKEv2 client for testing ePDG tunnel
 * establishment using the local SIM card via SimAuthClient (no OMAPI / external reader).
 */
public final class IkeV2Client {

    public interface Logger {
        void log(String line);
    }

    public static final class TunnelTestResult {
        public final boolean success;
        public final String summary;
        public final List<String> assignedIp4 = new ArrayList<>();
        public final List<String> assignedIp6 = new ArrayList<>();
        public final List<String> pcscfIp4 = new ArrayList<>();
        public final List<String> pcscfIp6 = new ArrayList<>();
        public final List<String> dnsList = new ArrayList<>();

        TunnelTestResult(boolean success, String summary) {
            this.success = success;
            this.summary = summary;
        }
    }

    public static final class IkeSession {
        public final DatagramSocket socket;
        public final InetAddress epdgAddr;
        public final byte[] spii;
        public final byte[] spir;
        public final IkeCrypto.IkeKeys ikeKeys;
        public int nextMsgId;
        public final byte[] childSpiIn;
        public final byte[] childSpiOut;
        public final int childEncrKeyLen;
        public final int childIntegAlg;
        public final IkeCrypto.EspKeys espKeys;
        public final String imsi;
        public final String mcc;
        public final String paddedMnc;
        public final TunnelTestResult tunnelResult;

        IkeSession(DatagramSocket socket, InetAddress epdgAddr, byte[] spii, byte[] spir,
                   IkeCrypto.IkeKeys ikeKeys, int nextMsgId,
                   byte[] childSpiIn, byte[] childSpiOut, int childEncrKeyLen, int childIntegAlg,
                   IkeCrypto.EspKeys espKeys, String imsi, String mcc, String paddedMnc,
                   TunnelTestResult tunnelResult) {
            this.socket = socket;
            this.epdgAddr = epdgAddr;
            this.spii = spii;
            this.spir = spir;
            this.ikeKeys = ikeKeys;
            this.nextMsgId = nextMsgId;
            this.childSpiIn = childSpiIn;
            this.childSpiOut = childSpiOut;
            this.childEncrKeyLen = childEncrKeyLen;
            this.childIntegAlg = childIntegAlg;
            this.espKeys = espKeys;
            this.imsi = imsi;
            this.mcc = mcc;
            this.paddedMnc = paddedMnc;
            this.tunnelResult = tunnelResult;
        }

        public byte[] buildEmptyInformationalResponse(int msgId) throws Exception {
            return buildEncryptedIkePacket(spii, spir, EX_INFORMATIONAL, false, msgId, ikeKeys, new ArrayList<>());
        }

        public void closeAndDelete() {
            sendIkeDelete(socket, epdgAddr, spii, spir, nextMsgId++, ikeKeys);
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    // IKEv2 payload types
    private static final int PL_NONE = 0;
    private static final int PL_SA = 33;
    private static final int PL_KE = 34;
    private static final int PL_IDI = 35;
    private static final int PL_IDR = 36;
    private static final int PL_AUTH = 39;
    private static final int PL_NONCE = 40;
    private static final int PL_NOTIFY = 41;
    private static final int PL_DELETE = 42;
    private static final int PL_TSI = 44;
    private static final int PL_TSR = 45;
    private static final int PL_SK = 46;
    private static final int PL_CP = 47;
    private static final int PL_EAP = 48;
    private static final int PL_SKF = 53;

    // Exchange types
    private static final int EX_IKE_SA_INIT = 34;
    private static final int EX_IKE_AUTH = 35;
    private static final int EX_INFORMATIONAL = 37;

    // EAP / AKA constants
    private static final int EAP_CODE_REQUEST = 1;
    private static final int EAP_CODE_RESPONSE = 2;
    private static final int EAP_CODE_SUCCESS = 3;
    private static final int EAP_CODE_FAILURE = 4;
    private static final int EAP_TYPE_AKA = 23;
    private static final int EAP_TYPE_AKA_PRIME = 50;

    private static final int AKA_SUBTYPE_CHALLENGE = 1;
    private static final int AKA_SUBTYPE_SYNC_FAILURE = 4;
    private static final int AKA_SUBTYPE_NOTIFICATION = 12;

    private static final int AT_RAND = 1;
    private static final int AT_AUTN = 2;
    private static final int AT_RES = 3;
    private static final int AT_AUTS = 4;
    private static final int AT_MAC = 11;
    private static final int AT_NOTIFICATION = 12;
    private static final int AT_KDF_INPUT = 23;
    private static final int AT_KDF = 24;

    private IkeV2Client() {}

    public static TunnelTestResult testEpdgTunnel(Context context, int subId, String mcc, String mnc,
                                                  String customEpdg, Logger logger) {
        try {
            IkeSession session = establishTunnel(context, subId, mcc, mnc, customEpdg, logger);
            session.closeAndDelete();
            logger.log("  • 已发送 IKE DELETE 释放测试会话");
            return session.tunnelResult;
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            if (!msg.contains("拒绝") && !msg.contains("超时")) {
                logger.log("✗ 异常终止: " + msg);
            }
            return new TunnelTestResult(false, msg);
        }
    }

    public static IkeSession establishTunnel(Context context, int subId, String mcc, String mnc,
                                             String customEpdg, Logger logger) throws Exception {
        logger.log("[1/6] 读取本机卡槽 IMSI (subId=" + subId + ")...");
        String imsi = SimAuthClient.getImsi(context, subId);
        logger.log("  ✓ IMSI = " + imsi);

        if ((mcc == null || mcc.isEmpty()) && imsi.length() >= 5) {
            mcc = imsi.substring(0, 3);
            mnc = imsi.substring(3, 5);
        }
        String paddedMnc = padMnc(mnc);
        String host = (customEpdg != null && !customEpdg.trim().isEmpty())
                ? customEpdg.trim()
                : String.format(Locale.US, "epdg.epc.mnc%s.mcc%s.pub.3gppnetwork.org", paddedMnc, mcc);

        logger.log("[2/6] 解析 ePDG 地址: " + host);
        InetAddress epdgAddr = resolveEpdgAddress(host, logger);

        try {
            return runHandshake(context, subId, imsi, mcc, paddedMnc, epdgAddr, false, logger);
        } catch (RetryAkaPrimeException retry) {
            logger.log("→ 自动切换 EAP-AKA' (前缀 6) 重试一次...");
            return runHandshake(context, subId, imsi, mcc, paddedMnc, epdgAddr, true, logger);
        }
    }

    private static final class RetryAkaPrimeException extends Exception {
        RetryAkaPrimeException() { super("RETRY_AKA_PRIME"); }
    }

    private static InetAddress resolveEpdgAddress(String host, Logger logger) throws IOException {
        InetAddress[] all = InetAddress.getAllByName(host);
        InetAddress chosen = null;
        for (InetAddress a : all) {
            String ip = a.getHostAddress();
            boolean isFake = ip.startsWith("198.18.");
            logger.log("  • 解析 IP: " + ip + (isFake ? " (代理 fake-IP)" : ""));
            if (chosen == null && a instanceof Inet4Address) {
                chosen = a;
            }
        }
        if (chosen == null) chosen = all[0];
        logger.log("  ✓ 选用目标 IP: " + chosen.getHostAddress());
        return chosen;
    }

    private static IkeSession runHandshake(Context context, int subId, String imsi,
                                           String mcc, String paddedMnc, InetAddress epdgAddr,
                                           boolean preferAkaPrime, Logger logger) throws Exception {
        String idPrefix = preferAkaPrime ? "6" : "0";
        String nai = idPrefix + imsi + "@nai.epc.mnc" + paddedMnc + ".mcc" + mcc + ".3gppnetwork.org";
        logger.log("  • 本端身份 IDi = " + nai);

        byte[] spii = IkeCrypto.randomBytes(8);
        byte[] spir = new byte[8];
        byte[] ni = IkeCrypto.randomBytes(32);
        IkeCrypto.DhKeyPair dh = IkeCrypto.generateDhGroup14();

        DatagramSocket socket = new DatagramSocket();
        try {
            socket.setSoTimeout(8000);

            // ---- Step 3: IKE_SA_INIT on UDP 500 ----
            logger.log("[3/6] 发送 IKE_SA_INIT (UDP 500, MODP-2048)...");
            int localPort = socket.getLocalPort();
            byte[] initSaPayload = buildIkeInitSaProposals();
            byte[] natSrcHash = computeNatHash(spii, spir, socket.getLocalAddress(), localPort);
            byte[] natDstHash = computeNatHash(spii, spir, epdgAddr, 500);

            List<TypedPayload> initPayloads = new ArrayList<>();
            initPayloads.add(new TypedPayload(PL_SA, initSaPayload));
            initPayloads.add(new TypedPayload(PL_KE, concatHeaderAndBody(new byte[]{0, 14, 0, 0}, dh.pubBytes)));
            initPayloads.add(new TypedPayload(PL_NONCE, ni));
            initPayloads.add(new TypedPayload(PL_NOTIFY, buildNotifyPayload(16388, natSrcHash))); // NAT_DETECTION_SOURCE_IP
            initPayloads.add(new TypedPayload(PL_NOTIFY, buildNotifyPayload(16389, natDstHash))); // NAT_DETECTION_DESTINATION_IP
            initPayloads.add(new TypedPayload(PL_NOTIFY, buildNotifyPayload(16430, new byte[0]))); // IKEV2_FRAGMENTATION_SUPPORTED

            byte[] ikeInitReq = buildIkePacket(spii, spir, PL_SA, EX_IKE_SA_INIT, true, 0, initPayloads);
            IkePacket initResp = sendAndReceive(socket, epdgAddr, 500, false, ikeInitReq, spii, 0, logger);

            spir = initResp.spir;
            for (TypedPayload n : initResp.findAll(PL_NOTIFY)) {
                int nType = ((n.data[2] & 0xFF) << 8) | (n.data[3] & 0xFF);
                if (nType < 16384) {
                    String errName = notifyErrorName(nType);
                    logger.log("✗ IKE_SA_INIT 被拒绝: Notify=" + nType + " (" + errName + ")");
                    throw new IOException("IKE_SA_INIT 拒绝: " + errName + " (" + nType + ")");
                }
            }

            TypedPayload sar1 = initResp.findFirst(PL_SA);
            TypedPayload ker = initResp.findFirst(PL_KE);
            TypedPayload nrPl = initResp.findFirst(PL_NONCE);
            if (sar1 == null || ker == null || nrPl == null) {
                throw new IOException("IKE_SA_INIT 响应缺少 SA/KE/Nonce");
            }

            int[] negotiated = parseSelectedIkeTransform(sar1.data);
            int encrKeyLen = negotiated[0];
            int prfAlg = negotiated[1];
            int integAlg = negotiated[2];
            byte[] peerPub = Arrays.copyOfRange(ker.data, 4, ker.data.length);
            byte[] nr = nrPl.data;
            byte[] dhShared = dh.computeSharedSecret(peerPub);
            IkeCrypto.IkeKeys keys = IkeCrypto.deriveIkeKeys(prfAlg, integAlg, encrKeyLen, ni, nr, spii, spir, dhShared);
            logger.log(String.format(Locale.US,
                    "  ✓ IKE_SA_INIT 成功 (AES-%d, PRF=%d, INTEG=%d)", encrKeyLen * 8, prfAlg, integAlg));

            // ---- Step 4: IKE_AUTH #1 on UDP 4500 (NAT-T) ----
            logger.log("[4/6] 切换 UDP 4500 发送 IKE_AUTH #1 (IDi + CP_CFG + SAi2)...");
            int msgId = 1;
            byte[] idiBody = buildIdPayloadBody(3, nai); // ID_RFC822_ADDR = 3
            byte[] idrBody = buildIdPayloadBody(2, "ims"); // ID_FQDN = 2
            byte[] cpReq = buildCpConfigRequest();
            byte[] espSpiIn = IkeCrypto.randomBytes(4);
            byte[] sa2 = buildEspSaProposals(espSpiIn);
            byte[] ts = buildTrafficSelectorBoth();

            List<TypedPayload> auth1Pls = new ArrayList<>();
            auth1Pls.add(new TypedPayload(PL_IDI, idiBody));
            auth1Pls.add(new TypedPayload(PL_IDR, idrBody));
            auth1Pls.add(new TypedPayload(PL_CP, cpReq));
            auth1Pls.add(new TypedPayload(PL_SA, sa2));
            auth1Pls.add(new TypedPayload(PL_TSI, ts));
            auth1Pls.add(new TypedPayload(PL_TSR, ts));
            auth1Pls.add(new TypedPayload(PL_NOTIFY, buildNotifyPayload(16384, new byte[0]))); // INITIAL_CONTACT
            auth1Pls.add(new TypedPayload(PL_NOTIFY, buildNotifyPayload(16396, new byte[0]))); // MOBIKE_SUPPORTED

            byte[] auth1Req = buildEncryptedIkePacket(spii, spir, EX_IKE_AUTH, true, msgId, keys, auth1Pls);
            List<TypedPayload> dec1 = sendAndDecrypt(socket, epdgAddr, spii, keys, auth1Req, msgId, logger);
            String err1 = checkNotifyErrors(dec1, logger);
            if (err1 != null) {
                sendIkeDelete(socket, epdgAddr, spii, spir, msgId + 1, keys);
                throw new IOException(err1);
            }

            TypedPayload eapReq1 = findInList(dec1, PL_EAP);
            if (eapReq1 == null) {
                throw new IOException("IKE_AUTH #1 响应中未收到 EAP 质询");
            }

            // ---- Step 5: Handle EAP-AKA / AKA' Challenge with local SIM ----
            byte[] currentEap = eapReq1.data;
            IkeCrypto.AkaKeys activeAkaKeys = null;
            boolean eapSuccess = false;
            for (int round = 0; round < 3; round++) {
                EapParsed eap = parseEap(currentEap);
                if (eap.code == EAP_CODE_SUCCESS) {
                    logger.log("  ✓ ePDG 返回 EAP-Success！");
                    eapSuccess = true;
                    break;
                }
                if (eap.code == EAP_CODE_FAILURE) {
                    sendIkeDelete(socket, epdgAddr, spii, spir, msgId + 1, keys);
                    if (!preferAkaPrime) {
                        throw new RetryAkaPrimeException();
                    }
                    throw new IOException("ePDG 返回 EAP-Failure（运营商拒绝认证）");
                }
                if (eap.code != EAP_CODE_REQUEST) {
                    throw new IOException("意外 EAP Code=" + eap.code);
                }

                if (eap.subtype == AKA_SUBTYPE_NOTIFICATION) {
                    int code = eap.notificationCode;
                    logger.log("  ! 收到 AKA-Notification code=" + code + " (" + akaNotificationName(code) + ")");
                    msgId++;
                    byte[] ackEap = buildEapNotificationResp(eap.identifier, eap.type);
                    byte[] req = buildEncryptedIkePacket(spii, spir, EX_IKE_AUTH, true, msgId, keys,
                            Arrays.asList(new TypedPayload(PL_EAP, ackEap)));
                    List<TypedPayload> dec = sendAndDecrypt(socket, epdgAddr, spii, keys, req, msgId, logger);
                    TypedPayload nextEap = findInList(dec, PL_EAP);
                    if (nextEap == null) {
                        String nErr = checkNotifyErrors(dec, logger);
                        throw new IOException(nErr != null ? nErr : ("AKA 通知中断 code=" + code));
                    }
                    currentEap = nextEap.data;
                    continue;
                }

                if (eap.subtype != AKA_SUBTYPE_CHALLENGE || eap.rand == null || eap.autn == null) {
                    throw new IOException("EAP 请求非 AKA-Challenge (type=" + eap.type + ", subtype=" + eap.subtype + ")");
                }

                boolean isPrime = (eap.type == EAP_TYPE_AKA_PRIME);
                logger.log("[5/6] 收到 " + (isPrime ? "EAP-AKA'" : "EAP-AKA")
                        + " 质询，调用本机 USIM 卡算鉴权...");
                SimAuthClient.AkaResult simRes = SimAuthClient.authenticateAka(context, subId, eap.rand, eap.autn);
                msgId++;

                if (simRes.syncFailure) {
                    logger.log("  ! USIM 返回 0xDC 同步失败，发送 Synchronization-Failure (AUTS)...");
                    byte[] syncEap = buildEapSyncFailureResp(eap.identifier, eap.type, simRes.auts);
                    byte[] req = buildEncryptedIkePacket(spii, spir, EX_IKE_AUTH, true, msgId, keys,
                            Arrays.asList(new TypedPayload(PL_EAP, syncEap)));
                    List<TypedPayload> dec = sendAndDecrypt(socket, epdgAddr, spii, keys, req, msgId, logger);
                    String nErr = checkNotifyErrors(dec, logger);
                    if (nErr != null) throw new IOException(nErr);
                    TypedPayload nextEap = findInList(dec, PL_EAP);
                    if (nextEap == null) throw new IOException("同步失败后未收到新 Challenge");
                    currentEap = nextEap.data;
                    continue;
                }

                logger.log("  ✓ USIM 鉴权成功 (RES=" + simRes.res.length + "B, CK=" + simRes.ck.length + "B, IK=" + simRes.ik.length + "B)");
                activeAkaKeys = isPrime
                        ? IkeCrypto.deriveEapAkaPrimeKeys(nai, simRes.ik, simRes.ck, eap.autn, eap.kdfInput)
                        : IkeCrypto.deriveEapAkaKeys(nai, simRes.ik, simRes.ck);

                byte[] respEap = buildEapChallengeResp(eap.identifier, isPrime, simRes.res, activeAkaKeys.kAut);
                byte[] auth2Req = buildEncryptedIkePacket(spii, spir, EX_IKE_AUTH, true, msgId, keys,
                        Arrays.asList(new TypedPayload(PL_EAP, respEap)));
                List<TypedPayload> dec2 = sendAndDecrypt(socket, epdgAddr, spii, keys, auth2Req, msgId, logger);
                String err2 = checkNotifyErrors(dec2, logger);
                if (err2 != null) {
                    sendIkeDelete(socket, epdgAddr, spii, spir, msgId + 1, keys);
                    throw new IOException(err2);
                }
                TypedPayload nextEap = findInList(dec2, PL_EAP);
                if (nextEap == null) {
                    throw new IOException("IKE_AUTH #2 未返回 EAP 结果");
                }
                currentEap = nextEap.data;
            }

            if (!eapSuccess || activeAkaKeys == null) {
                throw new IOException("未收到 EAP-Success 或未完成密钥派生");
            }

            // ---- Step 6: Final IKE_AUTH (AUTH payload using MSK) ----
            logger.log("[6/6] 发送最终 IKE_AUTH AUTH 完成隧道建立...");
            msgId++;
            byte[] authSig = IkeCrypto.computeEapIkeAuth(prfAlg, activeAkaKeys.msk, ikeInitReq, nr, keys.skPi, idiBody);
            byte[] authBody = IkeCrypto.concat(new byte[]{2, 0, 0, 0}, authSig);
            byte[] auth3Req = buildEncryptedIkePacket(spii, spir, EX_IKE_AUTH, true, msgId, keys,
                    Arrays.asList(new TypedPayload(PL_AUTH, authBody)));
            List<TypedPayload> dec3 = sendAndDecrypt(socket, epdgAddr, spii, keys, auth3Req, msgId, logger);
            String err3 = checkNotifyErrors(dec3, logger);
            if (err3 != null) {
                throw new IOException(err3);
            }

            TunnelTestResult finalRes = new TunnelTestResult(true, "ePDG 隧道建立成功！");
            TypedPayload cpReply = findInList(dec3, PL_CP);
            if (cpReply != null) {
                parseCpReply(cpReply.data, finalRes);
            }

            TypedPayload sar2 = findInList(dec3, PL_SA);
            byte[] childSpiOut = new byte[4];
            int childEncrKeyLen = 32;
            int childIntegAlg = IkeCrypto.AUTH_HMAC_SHA2_256_128;
            if (sar2 != null && sar2.data.length >= 12) {
                int spiSz = sar2.data[6] & 0xFF;
                if (spiSz == 4) {
                    System.arraycopy(sar2.data, 8, childSpiOut, 0, 4);
                }
                int[] childTr = parseSelectedIkeTransform(sar2.data);
                childEncrKeyLen = childTr[0];
                childIntegAlg = childTr[2];
            }
            IkeCrypto.EspKeys espKeys = IkeCrypto.deriveChildEspKeys(keys, childEncrKeyLen, childIntegAlg, ni, nr);

            logger.log("✓✓✓ ePDG 隧道建立成功！分配参数如下：");
            logger.log("  • 隧道 IPv4: " + (finalRes.assignedIp4.isEmpty() ? "无" : String.join(", ", finalRes.assignedIp4)));
            logger.log("  • 隧道 IPv6: " + (finalRes.assignedIp6.isEmpty() ? "无" : String.join(", ", finalRes.assignedIp6)));
            logger.log("  • P-CSCF v4: " + (finalRes.pcscfIp4.isEmpty() ? "无" : String.join(", ", finalRes.pcscfIp4)));
            logger.log("  • P-CSCF v6: " + (finalRes.pcscfIp6.isEmpty() ? "无" : String.join(", ", finalRes.pcscfIp6)));
            logger.log("  • 隧道 DNS: " + (finalRes.dnsList.isEmpty() ? "无" : String.join(", ", finalRes.dnsList)));
            logger.log(String.format(Locale.US, "  • Child SA: AES-%d, INTEG=%d, SPI_in=%s, SPI_out=%s",
                    childEncrKeyLen * 8, childIntegAlg,
                    hexSlice(espSpiIn, 0, 4), hexSlice(childSpiOut, 0, 4)));

            return new IkeSession(socket, epdgAddr, spii, spir, keys, msgId + 1,
                    espSpiIn, childSpiOut, childEncrKeyLen, childIntegAlg, espKeys,
                    imsi, mcc, paddedMnc, finalRes);
        } catch (Exception e) {
            try { socket.close(); } catch (Exception ignored) {}
            throw e;
        }
    }

    // ==================== Packet Builders & Parsers ====================

    private static final class TypedPayload {
        final int type;
        final byte[] data;

        TypedPayload(int type, byte[] data) {
            this.type = type;
            this.data = data;
        }
    }

    private static final class IkePacket {
        final byte[] spii;
        final byte[] spir;
        final int msgId;
        final List<TypedPayload> payloads;
        final byte[] rawWithoutIcv;
        final byte[] icv;

        IkePacket(byte[] spii, byte[] spir, int msgId, List<TypedPayload> payloads, byte[] rawWithoutIcv, byte[] icv) {
            this.spii = spii;
            this.spir = spir;
            this.msgId = msgId;
            this.payloads = payloads;
            this.rawWithoutIcv = rawWithoutIcv;
            this.icv = icv;
        }

        TypedPayload findFirst(int type) {
            return findInList(payloads, type);
        }

        List<TypedPayload> findAll(int type) {
            List<TypedPayload> out = new ArrayList<>();
            for (TypedPayload p : payloads) {
                if (p.type == type) out.add(p);
            }
            return out;
        }
    }

    private static TypedPayload findInList(List<TypedPayload> list, int type) {
        for (TypedPayload p : list) {
            if (p.type == type) return p;
        }
        return null;
    }

    private static IkePacket sendAndReceive(DatagramSocket socket, InetAddress addr, int port,
                                            boolean natT, byte[] ikeBytes, byte[] expectedSpii,
                                            int expectedMsgId, Logger logger) throws IOException {
        byte[] wire = natT ? IkeCrypto.concat(new byte[4], ikeBytes) : ikeBytes;
        DatagramPacket outPkt = new DatagramPacket(wire, wire.length, addr, port);
        for (int attempt = 0; attempt < 2; attempt++) {
            socket.send(outPkt);
            try {
                return receivePacket(socket, port, natT, expectedSpii, expectedMsgId, logger);
            } catch (SocketTimeoutException e) {
                if (attempt == 0) {
                    logger.log("  ! UDP " + port + " 超时，重传一次...");
                } else {
                    throw new SocketTimeoutException("UDP " + port + " 无响应（请检查英国节点是否支持 UDP 或被防火墙拦截）");
                }
            }
        }
        throw new IOException("No valid IKEv2 response");
    }

    private static IkePacket receivePacket(DatagramSocket socket, int port, boolean natT,
                                           byte[] expectedSpii, int expectedMsgId,
                                           Logger logger) throws IOException {
        byte[] buf = new byte[8192];
        while (true) {
            DatagramPacket inPkt = new DatagramPacket(buf, buf.length);
            socket.receive(inPkt);
            int len = inPkt.getLength();
            if (len == 1 && (buf[0] & 0xFF) == 0xFF) continue; // NAT keepalive
            int off = 0;
            if (natT) {
                if (len < 4 + 28) continue;
                if (buf[0] != 0 || buf[1] != 0 || buf[2] != 0 || buf[3] != 0) {
                    logger.log("  • 忽略 UDP " + port + " 非 IKE/ESP 包 (len=" + len + ")");
                    continue;
                }
                off = 4;
            } else {
                if (len >= 4 && buf[0] == 0 && buf[1] == 0 && buf[2] == 0 && buf[3] == 0) {
                    off = 4;
                }
                if (len - off < 28) continue;
            }
            byte[] pktBytes = Arrays.copyOfRange(buf, off, len);
            if ((pktBytes[17] & 0xFF) != 0x20) {
                continue;
            }
            if (expectedSpii != null && !Arrays.equals(Arrays.copyOf(pktBytes, 8), expectedSpii)) {
                continue;
            }
            try {
                IkePacket parsed = parseIkePacket(pktBytes);
                if (parsed.msgId == expectedMsgId) {
                    return parsed;
                }
            } catch (IOException ex) {
                logger.log("  ! 忽略异常 IKE 包: " + ex.getMessage());
            }
        }
    }

    private static List<TypedPayload> sendAndDecrypt(DatagramSocket socket, InetAddress addr,
                                                     byte[] spii, IkeCrypto.IkeKeys keys,
                                                     byte[] ikeBytes, int expectedMsgId,
                                                     Logger logger) throws Exception {
        IkePacket first = sendAndReceive(socket, addr, 4500, true, ikeBytes, spii, expectedMsgId, logger);
        TypedPayload skf = first.findFirst(PL_SKF);
        if (skf == null) {
            return decryptSk(first, keys);
        }

        Map<Integer, byte[]> frags = new LinkedHashMap<>();
        int totalFrags = -1;
        int innerFirst = PL_NONE;
        IkePacket current = first;
        while (true) {
            TypedPayload fragPl = current.findFirst(PL_SKF);
            if (fragPl != null && fragPl.data.length >= 4) {
                int fragNum = ((fragPl.data[0] & 0xFF) << 8) | (fragPl.data[1] & 0xFF);
                int total = ((fragPl.data[2] & 0xFF) << 8) | (fragPl.data[3] & 0xFF);
                if (totalFrags < 0) totalFrags = total;
                byte[] plain = verifyAndDecryptSkBody(current.rawWithoutIcv, fragPl.data, 4, keys);
                if (fragNum == 1) {
                    innerFirst = current.rawWithoutIcv[28] & 0xFF;
                }
                frags.put(fragNum, plain);
                logger.log("  • 收到 IKEv2 分片 " + fragNum + "/" + totalFrags);
                if (totalFrags > 0 && frags.size() >= totalFrags) {
                    break;
                }
            }
            current = receivePacket(socket, 4500, true, spii, expectedMsgId, logger);
        }
        ByteArrayOutputStream reassembled = new ByteArrayOutputStream();
        for (int i = 1; i <= totalFrags; i++) {
            byte[] part = frags.get(i);
            if (part == null) {
                throw new IOException("缺少 IKEv2 分片 #" + i);
            }
            reassembled.write(part);
        }
        byte[] allPlain = reassembled.toByteArray();
        return parsePayloadChain(allPlain, 0, allPlain.length, innerFirst);
    }

    private static byte[] buildIkePacket(byte[] spii, byte[] spir, int firstPayload,
                                         int exchangeType, boolean initiator, int msgId,
                                         List<TypedPayload> payloads) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (int i = 0; i < payloads.size(); i++) {
            TypedPayload p = payloads.get(i);
            int next = (i + 1 < payloads.size()) ? payloads.get(i + 1).type : PL_NONE;
            int pLen = 4 + p.data.length;
            body.write(next);
            body.write(0); // critical=0
            body.write((pLen >> 8) & 0xFF);
            body.write(pLen & 0xFF);
            body.write(p.data);
        }
        byte[] b = body.toByteArray();
        int totalLen = 28 + b.length;
        ByteBuffer hdr = ByteBuffer.allocate(totalLen);
        hdr.put(spii);
        hdr.put(spir);
        hdr.put((byte) (payloads.isEmpty() ? PL_NONE : firstPayload));
        hdr.put((byte) 0x20); // IKEv2
        hdr.put((byte) exchangeType);
        hdr.put((byte) (initiator ? 0x08 : 0x20));
        hdr.putInt(msgId);
        hdr.putInt(totalLen);
        hdr.put(b);
        return hdr.array();
    }

    private static byte[] buildEncryptedIkePacket(byte[] spii, byte[] spir, int exchangeType,
                                                  boolean initiator, int msgId,
                                                  IkeCrypto.IkeKeys keys,
                                                  List<TypedPayload> innerPayloads) throws Exception {
        ByteArrayOutputStream inner = new ByteArrayOutputStream();
        for (int i = 0; i < innerPayloads.size(); i++) {
            TypedPayload p = innerPayloads.get(i);
            int next = (i + 1 < innerPayloads.size()) ? innerPayloads.get(i + 1).type : PL_NONE;
            int pLen = 4 + p.data.length;
            inner.write(next);
            inner.write(0);
            inner.write((pLen >> 8) & 0xFF);
            inner.write(pLen & 0xFF);
            inner.write(p.data);
        }
        byte[] enc = IkeCrypto.encryptSkPayload(keys.skEi, inner.toByteArray());
        int icvLen = IkeCrypto.icvLen(keys.integAlg);
        int skPayloadLen = 4 + enc.length + icvLen;
        int totalLen = 28 + skPayloadLen;

        int innerFirst = innerPayloads.isEmpty() ? PL_NONE : innerPayloads.get(0).type;
        ByteBuffer preIcv = ByteBuffer.allocate(28 + 4 + enc.length);
        preIcv.put(spii);
        preIcv.put(spir);
        preIcv.put((byte) PL_SK);
        preIcv.put((byte) 0x20);
        preIcv.put((byte) exchangeType);
        preIcv.put((byte) (initiator ? 0x08 : 0x20));
        preIcv.putInt(msgId);
        preIcv.putInt(totalLen);
        preIcv.put((byte) innerFirst);
        preIcv.put((byte) 0);
        preIcv.putShort((short) skPayloadLen);
        preIcv.put(enc);

        byte[] preBytes = preIcv.array();
        byte[] icv = IkeCrypto.computeIcv(keys.integAlg, keys.skAi, preBytes);
        return IkeCrypto.concat(preBytes, icv);
    }

    private static IkePacket parseIkePacket(byte[] pkt) throws IOException {
        ByteBuffer bb = ByteBuffer.wrap(pkt);
        byte[] spii = new byte[8];
        byte[] spir = new byte[8];
        bb.get(spii);
        bb.get(spir);
        int nextPayload = bb.get() & 0xFF;
        bb.get(); // version
        bb.get(); // exchangeType
        bb.get(); // flags
        int msgId = bb.getInt();
        int totalLen = bb.getInt();
        if (totalLen > pkt.length) totalLen = pkt.length;

        List<TypedPayload> list = parsePayloadChain(pkt, 28, totalLen, nextPayload);
        byte[] withoutIcv = null;
        byte[] icv = null;
        if (!list.isEmpty() && (list.get(0).type == PL_SK || list.get(0).type == PL_SKF)) {
            // Keep raw packet slice so caller can verify ICV once icvLen is known
            withoutIcv = Arrays.copyOf(pkt, totalLen);
        }
        return new IkePacket(spii, spir, msgId, list, withoutIcv, icv);
    }

    private static List<TypedPayload> decryptSk(IkePacket pkt, IkeCrypto.IkeKeys keys) throws Exception {
        TypedPayload sk = pkt.findFirst(PL_SK);
        if (sk == null) {
            return pkt.payloads;
        }
        byte[] plain = verifyAndDecryptSkBody(pkt.rawWithoutIcv, sk.data, 0, keys);
        int innerFirst = pkt.rawWithoutIcv[28] & 0xFF;
        return parsePayloadChain(plain, 0, plain.length, innerFirst);
    }

    private static byte[] verifyAndDecryptSkBody(byte[] rawPkt, byte[] skData, int cipherOffset,
                                                 IkeCrypto.IkeKeys keys) throws Exception {
        int icvLen = IkeCrypto.icvLen(keys.integAlg);
        if (rawPkt == null || rawPkt.length <= 32 + cipherOffset + icvLen || skData.length <= cipherOffset + icvLen) {
            throw new IllegalStateException("Malformed SK/SKF packet");
        }
        byte[] preIcv = Arrays.copyOfRange(rawPkt, 0, rawPkt.length - icvLen);
        byte[] actualIcv = Arrays.copyOfRange(rawPkt, rawPkt.length - icvLen, rawPkt.length);
        byte[] expectedIcv = IkeCrypto.computeIcv(keys.integAlg, keys.skAr, preIcv);
        if (!Arrays.equals(actualIcv, expectedIcv)) {
            throw new SecurityException("IKEv2 SK ICV 校验失败");
        }
        byte[] ivAndCipher = Arrays.copyOfRange(skData, cipherOffset, skData.length - icvLen);
        return IkeCrypto.decryptSkPayload(keys.skEr, ivAndCipher);
    }

    private static List<TypedPayload> parsePayloadChain(byte[] buf, int off, int end, int nextType) throws IOException {
        List<TypedPayload> list = new ArrayList<>();
        int cur = off;
        int type = nextType;
        while (type != PL_NONE && cur + 4 <= end) {
            int next = buf[cur] & 0xFF;
            int len = ((buf[cur + 2] & 0xFF) << 8) | (buf[cur + 3] & 0xFF);
            if (len < 4 || cur + len > end) {
                throw new IOException("Invalid IKE payload len=" + len + " type=" + type
                        + " (end=" + end + ", hex=" + hexSlice(buf, Math.max(0, cur - 4), Math.min(end, cur + 28)) + ")");
            }
            byte[] data = Arrays.copyOfRange(buf, cur + 4, cur + len);
            list.add(new TypedPayload(type, data));
            cur += len;
            type = next;
        }
        return list;
    }

    private static String hexSlice(byte[] b, int from, int to) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < to; i++) {
            sb.append(String.format(Locale.US, "%02X", b[i] & 0xFF));
        }
        return sb.toString();
    }

    private static byte[] buildIkeInitSaProposals() throws IOException {
        // 4 compatible proposals: AES256/128 + SHA256/SHA1 + MODP2048
        int[][] combos = {
                {256, IkeCrypto.PRF_HMAC_SHA2_256, IkeCrypto.AUTH_HMAC_SHA2_256_128},
                {128, IkeCrypto.PRF_HMAC_SHA2_256, IkeCrypto.AUTH_HMAC_SHA2_256_128},
                {256, IkeCrypto.PRF_HMAC_SHA1, IkeCrypto.AUTH_HMAC_SHA1_96},
                {128, IkeCrypto.PRF_HMAC_SHA1, IkeCrypto.AUTH_HMAC_SHA1_96}
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < combos.length; i++) {
            boolean last = (i == combos.length - 1);
            byte[] t1 = buildTransform(true, 1, IkeCrypto.ENCR_AES_CBC, combos[i][0]);
            byte[] t2 = buildTransform(true, 2, combos[i][1], -1);
            byte[] t3 = buildTransform(true, 3, combos[i][2], -1);
            byte[] t4 = buildTransform(false, 4, IkeCrypto.DH_GROUP_14_MODP2048, -1);
            byte[] transforms = IkeCrypto.concat(t1, t2, t3, t4);
            int propLen = 8 + transforms.length;
            out.write(last ? 0 : 2);
            out.write(0);
            out.write((propLen >> 8) & 0xFF);
            out.write(propLen & 0xFF);
            out.write(i + 1); // Proposal #
            out.write(1);     // Protocol IKE = 1
            out.write(0);     // SPI size = 0
            out.write(4);     // Num transforms
            out.write(transforms);
        }
        return out.toByteArray();
    }

    private static byte[] buildEspSaProposals(byte[] spi) throws IOException {
        int[][] combos = {
                {256, IkeCrypto.AUTH_HMAC_SHA2_256_128},
                {128, IkeCrypto.AUTH_HMAC_SHA2_256_128},
                {256, IkeCrypto.AUTH_HMAC_SHA1_96},
                {128, IkeCrypto.AUTH_HMAC_SHA1_96}
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < combos.length; i++) {
            boolean last = (i == combos.length - 1);
            byte[] t1 = buildTransform(true, 1, IkeCrypto.ENCR_AES_CBC, combos[i][0]);
            byte[] t2 = buildTransform(true, 3, combos[i][1], -1);
            byte[] t3 = buildTransform(false, 5, 0, -1); // ESN = No Extended Sequence Numbers
            byte[] transforms = IkeCrypto.concat(t1, t2, t3);
            int propLen = 8 + spi.length + transforms.length;
            out.write(last ? 0 : 2);
            out.write(0);
            out.write((propLen >> 8) & 0xFF);
            out.write(propLen & 0xFF);
            out.write(i + 1);
            out.write(3); // Protocol ESP = 3
            out.write(spi.length);
            out.write(3);
            out.write(spi);
            out.write(transforms);
        }
        return out.toByteArray();
    }

    private static byte[] buildTransform(boolean hasMore, int tType, int tId, int keyLenBits) {
        int len = (keyLenBits > 0) ? 12 : 8;
        ByteBuffer bb = ByteBuffer.allocate(len);
        bb.put((byte) (hasMore ? 3 : 0));
        bb.put((byte) 0);
        bb.putShort((short) len);
        bb.put((byte) tType);
        bb.put((byte) 0);
        bb.putShort((short) tId);
        if (keyLenBits > 0) {
            bb.putShort((short) 0x800E); // TV Attribute Type 14 (Key Length)
            bb.putShort((short) keyLenBits);
        }
        return bb.array();
    }

    private static int[] parseSelectedIkeTransform(byte[] saData) {
        int encrKeyLen = 32;
        int prfAlg = IkeCrypto.PRF_HMAC_SHA2_256;
        int integAlg = IkeCrypto.AUTH_HMAC_SHA2_256_128;

        int numTrans = saData[7] & 0xFF;
        int spiSize = saData[6] & 0xFF;
        int off = 8 + spiSize;
        for (int i = 0; i < numTrans && off + 8 <= saData.length; i++) {
            int tLen = ((saData[off + 2] & 0xFF) << 8) | (saData[off + 3] & 0xFF);
            int tType = saData[off + 4] & 0xFF;
            int tId = ((saData[off + 6] & 0xFF) << 8) | (saData[off + 7] & 0xFF);
            if (tType == 1 && tLen >= 12) {
                int bits = ((saData[off + 10] & 0xFF) << 8) | (saData[off + 11] & 0xFF);
                encrKeyLen = bits / 8;
            } else if (tType == 2) {
                prfAlg = tId;
            } else if (tType == 3) {
                integAlg = tId;
            }
            off += tLen;
        }
        return new int[]{encrKeyLen, prfAlg, integAlg};
    }

    private static byte[] buildIdPayloadBody(int idType, String identity) {
        byte[] idBytes = identity.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[4 + idBytes.length];
        out[0] = (byte) idType;
        System.arraycopy(idBytes, 0, out, 4, idBytes.length);
        return out;
    }

    private static byte[] buildNotifyPayload(int notifyType, byte[] data) {
        ByteBuffer bb = ByteBuffer.allocate(4 + data.length);
        bb.put((byte) 0); // Protocol ID
        bb.put((byte) 0); // SPI size
        bb.putShort((short) notifyType);
        bb.put(data);
        return bb.array();
    }

    private static byte[] computeNatHash(byte[] spii, byte[] spir, InetAddress addr, int port) throws Exception {
        byte[] ip = addr != null ? addr.getAddress() : new byte[4];
        ByteBuffer bb = ByteBuffer.allocate(16 + 2 + ip.length);
        bb.put(spii);
        bb.put(spir);
        bb.putShort((short) port);
        bb.put(ip);
        return IkeCrypto.sha1(bb.array());
    }

    private static byte[] buildCpConfigRequest() {
        int[] attrs = {1, 3, 8, 10, 16384, 16386}; // IP4, DNS4, IP6, DNS6, PCSCF_IP4, PCSCF_IP6
        ByteBuffer bb = ByteBuffer.allocate(4 + attrs.length * 4);
        bb.put((byte) 1); // CFG_REQUEST
        bb.put((byte) 0);
        bb.putShort((short) 0);
        for (int a : attrs) {
            bb.putShort((short) a);
            bb.putShort((short) 0);
        }
        return bb.array();
    }

    private static void parseCpReply(byte[] cpData, TunnelTestResult out) throws IOException {
        if (cpData.length < 4) return;
        int off = 4;
        while (off + 4 <= cpData.length) {
            int type = ((cpData[off] & 0xFF) << 8) | (cpData[off + 1] & 0xFF);
            int len = ((cpData[off + 2] & 0xFF) << 8) | (cpData[off + 3] & 0xFF);
            off += 4;
            if (off + len > cpData.length) break;
            byte[] val = Arrays.copyOfRange(cpData, off, off + len);
            off += len;
            if (val.length == 4 || val.length == 16) {
                String ip = InetAddress.getByAddress(val).getHostAddress();
                if (type == 1) out.assignedIp4.add(ip);
                else if (type == 8) out.assignedIp6.add(ip);
                else if (type == 3 || type == 10) out.dnsList.add(ip);
                else if (type == 16384) out.pcscfIp4.add(ip);
                else if (type == 16386) out.pcscfIp6.add(ip);
            }
        }
    }

    private static byte[] buildTrafficSelectorBoth() {
        ByteBuffer bb = ByteBuffer.allocate(4 + 16 + 40);
        bb.put((byte) 2); // Number of TS
        bb.put((byte) 0);
        bb.putShort((short) 0);
        // TS_IPV4_ADDR_RANGE (7), len 16
        bb.put((byte) 7).put((byte) 0).putShort((short) 16);
        bb.putShort((short) 0).putShort((short) 0xFFFF);
        bb.put(new byte[]{0, 0, 0, 0});
        bb.put(new byte[]{(byte) 255, (byte) 255, (byte) 255, (byte) 255});
        // TS_IPV6_ADDR_RANGE (8), len 40
        bb.put((byte) 8).put((byte) 0).putShort((short) 40);
        bb.putShort((short) 0).putShort((short) 0xFFFF);
        bb.put(new byte[16]);
        byte[] ffff = new byte[16];
        Arrays.fill(ffff, (byte) 0xFF);
        bb.put(ffff);
        return bb.array();
    }

    private static void sendIkeDelete(DatagramSocket socket, InetAddress addr,
                                      byte[] spii, byte[] spir, int msgId, IkeCrypto.IkeKeys keys) {
        try {
            byte[] del = new byte[]{1, 0, 0, 0}; // Proto=IKE(1), SPI size=0, #SPIs=0
            byte[] pkt = buildEncryptedIkePacket(spii, spir, EX_INFORMATIONAL, true, msgId, keys,
                    Arrays.asList(new TypedPayload(PL_DELETE, del)));
            byte[] wire = IkeCrypto.concat(new byte[4], pkt);
            socket.send(new DatagramPacket(wire, wire.length, addr, 4500));
        } catch (Exception ignored) {
        }
    }

    private static String checkNotifyErrors(List<TypedPayload> list, Logger logger) {
        for (TypedPayload p : list) {
            if (p.type != PL_NOTIFY || p.data.length < 4) continue;
            int nType = ((p.data[2] & 0xFF) << 8) | (p.data[3] & 0xFF);
            if (nType < 16384) {
                String name = notifyErrorName(nType);
                logger.log("✗ ePDG 返回 Notify 错误: " + nType + " (" + name + ")");
                return "ePDG 拒绝: " + name + " (" + nType + ")";
            }
        }
        return null;
    }

    // ==================== EAP-AKA / AKA' Helpers ====================

    private static final class EapParsed {
        int code;
        int identifier;
        int type;
        int subtype;
        byte[] rand;
        byte[] autn;
        byte[] kdfInput;
        int notificationCode = -1;
    }

    private static EapParsed parseEap(byte[] data) {
        EapParsed e = new EapParsed();
        if (data.length < 4) return e;
        e.code = data[0] & 0xFF;
        e.identifier = data[1] & 0xFF;
        if (data.length < 8) return e;
        e.type = data[4] & 0xFF;
        e.subtype = data[5] & 0xFF;

        int off = 8;
        while (off + 2 <= data.length) {
            int attrType = data[off] & 0xFF;
            int attrLenWords = data[off + 1] & 0xFF;
            int attrBytes = attrLenWords * 4;
            if (attrBytes < 4 || off + attrBytes > data.length) break;
            byte[] val = Arrays.copyOfRange(data, off + 2, off + attrBytes);
            if (attrType == AT_RAND && val.length >= 18) {
                e.rand = Arrays.copyOfRange(val, 2, 18);
            } else if (attrType == AT_AUTN && val.length >= 18) {
                e.autn = Arrays.copyOfRange(val, 2, 18);
            } else if (attrType == AT_NOTIFICATION && val.length >= 2) {
                e.notificationCode = ((val[0] & 0xFF) << 8) | (val[1] & 0xFF);
            } else if (attrType == AT_KDF_INPUT && val.length >= 2) {
                int nameLen = ((val[0] & 0xFF) << 8) | (val[1] & 0xFF);
                if (2 + nameLen <= val.length) {
                    e.kdfInput = Arrays.copyOfRange(val, 2, 2 + nameLen);
                }
            }
            off += attrBytes;
        }
        return e;
    }

    private static byte[] buildEapChallengeResp(int id, boolean isPrime, byte[] res, byte[] kAut) throws Exception {
        int eapType = isPrime ? EAP_TYPE_AKA_PRIME : EAP_TYPE_AKA;
        // AT_RES: Type(3), LenWords, ResBitLen(2), res, pad
        int resAttrRaw = 4 + res.length;
        int resAttrLen = ((resAttrRaw + 3) / 4) * 4;
        ByteBuffer atRes = ByteBuffer.allocate(resAttrLen);
        atRes.put((byte) AT_RES);
        atRes.put((byte) (resAttrLen / 4));
        atRes.putShort((short) (res.length * 8));
        atRes.put(res);

        // AT_MAC: Type(11), LenWords=5 (20B), Reserved(2), MAC(16)
        byte[] atMacPlaceholder = new byte[20];
        atMacPlaceholder[0] = (byte) AT_MAC;
        atMacPlaceholder[1] = 5;

        int totalLen = 8 + resAttrLen + 20;
        ByteBuffer pkt = ByteBuffer.allocate(totalLen);
        pkt.put((byte) EAP_CODE_RESPONSE);
        pkt.put((byte) id);
        pkt.putShort((short) totalLen);
        pkt.put((byte) eapType);
        pkt.put((byte) AKA_SUBTYPE_CHALLENGE);
        pkt.putShort((short) 0);
        pkt.put(atRes.array());
        int macValueOffset = 8 + resAttrLen + 4;
        pkt.put(atMacPlaceholder);

        byte[] eapBytes = pkt.array();
        byte[] mac16 = IkeCrypto.computeAtMac(isPrime, kAut, eapBytes);
        System.arraycopy(mac16, 0, eapBytes, macValueOffset, 16);
        return eapBytes;
    }

    private static byte[] buildEapSyncFailureResp(int id, int eapType, byte[] auts) {
        // AT_AUTS: Type(4), LenWords=4 (16B), AUTS(14B) — NO AT_MAC allowed
        ByteBuffer pkt = ByteBuffer.allocate(8 + 16);
        pkt.put((byte) EAP_CODE_RESPONSE);
        pkt.put((byte) id);
        pkt.putShort((short) (8 + 16));
        pkt.put((byte) eapType);
        pkt.put((byte) AKA_SUBTYPE_SYNC_FAILURE);
        pkt.putShort((short) 0);
        pkt.put((byte) AT_AUTS);
        pkt.put((byte) 4);
        pkt.put(Arrays.copyOf(auts, 14));
        return pkt.array();
    }

    private static byte[] buildEapNotificationResp(int id, int eapType) {
        ByteBuffer pkt = ByteBuffer.allocate(8);
        pkt.put((byte) EAP_CODE_RESPONSE);
        pkt.put((byte) id);
        pkt.putShort((short) 8);
        pkt.put((byte) eapType);
        pkt.put((byte) AKA_SUBTYPE_NOTIFICATION);
        pkt.putShort((short) 0);
        return pkt.array();
    }

    private static byte[] concatHeaderAndBody(byte[] a, byte[] b) {
        return IkeCrypto.concat(a, b);
    }

    private static String padMnc(String mnc) {
        if (mnc == null) return "000";
        if (mnc.length() == 1) return "00" + mnc;
        if (mnc.length() == 2) return "0" + mnc;
        return mnc;
    }

    private static String notifyErrorName(int code) {
        Map<Integer, String> m = new LinkedHashMap<>();
        m.put(1, "UNSUPPORTED_CRITICAL_PAYLOAD");
        m.put(4, "INVALID_IKE_SPI");
        m.put(7, "INVALID_SYNTAX");
        m.put(14, "NO_PROPOSAL_CHOSEN");
        m.put(17, "INVALID_KE_PAYLOAD");
        m.put(24, "AUTHENTICATION_FAILED");
        m.put(34, "SINGLE_PAIR_REQUIRED");
        m.put(35, "NO_ADDITIONAL_SAS");
        m.put(36, "INTERNAL_ADDRESS_FAILURE");
        m.put(37, "FAILED_CP_REQUIRED");
        m.put(38, "TS_UNACCEPTABLE");
        m.put(8192, "3GPP_PDN_CONNECTION_REJECTION");
        m.put(8193, "3GPP_MAX_CONNECTION_REACHED");
        m.put(9000, "3GPP_NON_3GPP_ACCESS_TO_EPC_NOT_ALLOWED");
        m.put(9001, "3GPP_USER_UNKNOWN");
        m.put(9002, "3GPP_NO_APN_SUBSCRIPTION");
        m.put(9003, "3GPP_AUTHORIZATION_REJECTED");
        m.put(10500, "3GPP_ROAMING_NOT_ALLOWED");
        m.put(11000, "3GPP_NETWORK_FAILURE");
        String hit = m.get(code);
        return hit != null ? hit : ("NOTIFY_" + code);
    }

    private static String akaNotificationName(int code) {
        switch (code) {
            case 0: return "General failure after auth";
            case 1026: return "User has been temporarily denied access";
            case 1031: return "User has not subscribed to the requested service";
            case 16384: return "General failure";
            case 32768: return "Success (user authenticated)";
            default: return "Code " + code;
        }
    }
}
