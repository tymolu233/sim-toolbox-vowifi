package com.simtool.manager.vowifi;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java cryptographic primitives for IKEv2 (RFC 7296 / RFC 3526 MODP-2048),
 * EAP-AKA (RFC 4187), and EAP-AKA' (RFC 5448).
 */
public final class IkeCrypto {

    public static final int PRF_HMAC_SHA1 = 2;
    public static final int PRF_HMAC_SHA2_256 = 5;

    public static final int AUTH_HMAC_SHA1_96 = 2;
    public static final int AUTH_HMAC_SHA2_256_128 = 12;

    public static final int ENCR_AES_CBC = 12;
    public static final int DH_GROUP_14_MODP2048 = 14;

    private static final SecureRandom RNG = new SecureRandom();

    // RFC 3526 Section 3: 2048-bit MODP Group (Group 14)
    private static final BigInteger MODP2048_P = new BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1"
                    + "29024E088A67CC74020BBEA63B139B22514A08798E3404DD"
                    + "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245"
                    + "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED"
                    + "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3D"
                    + "C2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F"
                    + "83655D23DCA3AD961C62F356208552BB9ED529077096966D"
                    + "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B"
                    + "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9"
                    + "DE2BCBF6955817183995497CEA956AE515D2261898FA0510"
                    + "15728E5A8AACAA68FFFFFFFFFFFFFFFF", 16);
    private static final BigInteger MODP2048_G = BigInteger.valueOf(2);

    private IkeCrypto() {}

    public static byte[] randomBytes(int len) {
        byte[] b = new byte[len];
        RNG.nextBytes(b);
        return b;
    }

    public static final class DhKeyPair {
        public final BigInteger priv;
        public final byte[] pubBytes;

        public DhKeyPair(BigInteger priv, byte[] pubBytes) {
            this.priv = priv;
            this.pubBytes = pubBytes;
        }

        public byte[] computeSharedSecret(byte[] peerPubBytes) {
            BigInteger peer = new BigInteger(1, peerPubBytes);
            BigInteger shared = peer.modPow(priv, MODP2048_P);
            return toFixedLength(shared, 256);
        }
    }

    public static DhKeyPair generateDhGroup14() {
        byte[] privBytes = randomBytes(255);
        privBytes[0] |= 0x40;
        BigInteger priv = new BigInteger(1, privBytes);
        BigInteger pub = MODP2048_G.modPow(priv, MODP2048_P);
        return new DhKeyPair(priv, toFixedLength(pub, 256));
    }

    public static final class IkeKeys {
        public final int prfAlg;
        public final int integAlg;
        public final int encrKeyLen;
        public final byte[] skD;
        public final byte[] skAi;
        public final byte[] skAr;
        public final byte[] skEi;
        public final byte[] skEr;
        public final byte[] skPi;
        public final byte[] skPr;

        public IkeKeys(int prfAlg, int integAlg, int encrKeyLen,
                       byte[] skD, byte[] skAi, byte[] skAr,
                       byte[] skEi, byte[] skEr, byte[] skPi, byte[] skPr) {
            this.prfAlg = prfAlg;
            this.integAlg = integAlg;
            this.encrKeyLen = encrKeyLen;
            this.skD = skD;
            this.skAi = skAi;
            this.skAr = skAr;
            this.skEi = skEi;
            this.skEr = skEr;
            this.skPi = skPi;
            this.skPr = skPr;
        }
    }

    public static IkeKeys deriveIkeKeys(int prfAlg, int integAlg, int encrKeyLen,
                                          byte[] ni, byte[] nr, byte[] spii, byte[] spir,
                                          byte[] dhShared) throws GeneralSecurityException {
        byte[] nonces = concat(ni, nr);
        byte[] skeyseed = prf(prfAlg, nonces, dhShared);
        byte[] seed = concat(nonces, spii, spir);

        int prfKeyLen = (prfAlg == PRF_HMAC_SHA2_256) ? 32 : 20;
        int integKeyLen = (integAlg == AUTH_HMAC_SHA2_256_128) ? 32 : 20;
        int totalLen = prfKeyLen + integKeyLen * 2 + encrKeyLen * 2 + prfKeyLen * 2;
        byte[] keyMat = prfPlus(prfAlg, skeyseed, seed, totalLen);

        int off = 0;
        byte[] skD = Arrays.copyOfRange(keyMat, off, off += prfKeyLen);
        byte[] skAi = Arrays.copyOfRange(keyMat, off, off += integKeyLen);
        byte[] skAr = Arrays.copyOfRange(keyMat, off, off += integKeyLen);
        byte[] skEi = Arrays.copyOfRange(keyMat, off, off += encrKeyLen);
        byte[] skEr = Arrays.copyOfRange(keyMat, off, off += encrKeyLen);
        byte[] skPi = Arrays.copyOfRange(keyMat, off, off += prfKeyLen);
        byte[] skPr = Arrays.copyOfRange(keyMat, off, off + prfKeyLen);
        return new IkeKeys(prfAlg, integAlg, encrKeyLen, skD, skAi, skAr, skEi, skEr, skPi, skPr);
    }

    public static final class EspKeys {
        public final byte[] ei;
        public final byte[] ai;
        public final byte[] er;
        public final byte[] ar;

        public EspKeys(byte[] ei, byte[] ai, byte[] er, byte[] ar) {
            this.ei = ei;
            this.ai = ai;
            this.er = er;
            this.ar = ar;
        }
    }

    public static EspKeys deriveChildEspKeys(IkeKeys ikeKeys, int childEncrKeyLen, int childIntegAlg,
                                             byte[] ni, byte[] nr) throws GeneralSecurityException {
        int childIntegKeyLen = (childIntegAlg == AUTH_HMAC_SHA2_256_128) ? 32 : 20;
        int totalLen = childEncrKeyLen * 2 + childIntegKeyLen * 2;
        byte[] keyMat = prfPlus(ikeKeys.prfAlg, ikeKeys.skD, concat(ni, nr), totalLen);
        int off = 0;
        byte[] ei = Arrays.copyOfRange(keyMat, off, off += childEncrKeyLen);
        byte[] ai = Arrays.copyOfRange(keyMat, off, off += childIntegKeyLen);
        byte[] er = Arrays.copyOfRange(keyMat, off, off += childEncrKeyLen);
        byte[] ar = Arrays.copyOfRange(keyMat, off, off + childIntegKeyLen);
        return new EspKeys(ei, ai, er, ar);
    }

    public static byte[] prf(int prfAlg, byte[] key, byte[] data) throws GeneralSecurityException {
        String jce = (prfAlg == PRF_HMAC_SHA2_256) ? "HmacSHA256" : "HmacSHA1";
        return hmac(jce, key, data);
    }

    public static byte[] prfPlus(int prfAlg, byte[] key, byte[] seed, int outLen) throws GeneralSecurityException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] prev = new byte[0];
        int counter = 1;
        while (out.size() < outLen) {
            byte[] input = new byte[prev.length + seed.length + 1];
            System.arraycopy(prev, 0, input, 0, prev.length);
            System.arraycopy(seed, 0, input, prev.length, seed.length);
            input[input.length - 1] = (byte) counter++;
            prev = prf(prfAlg, key, input);
            out.write(prev, 0, prev.length);
        }
        return Arrays.copyOf(out.toByteArray(), outLen);
    }

    public static int icvLen(int integAlg) {
        return (integAlg == AUTH_HMAC_SHA2_256_128) ? 16 : 12;
    }

    public static byte[] computeIcv(int integAlg, byte[] key, byte[] packetWithoutIcv) throws GeneralSecurityException {
        String jce = (integAlg == AUTH_HMAC_SHA2_256_128) ? "HmacSHA256" : "HmacSHA1";
        byte[] full = hmac(jce, key, packetWithoutIcv);
        return Arrays.copyOf(full, icvLen(integAlg));
    }

    public static byte[] encryptSkPayload(byte[] skEi, byte[] plainInner) throws GeneralSecurityException {
        int blockSize = 16;
        int rem = (plainInner.length + 1) % blockSize;
        int padLen = (rem == 0) ? 0 : (blockSize - rem);
        byte[] padded = new byte[plainInner.length + padLen + 1];
        System.arraycopy(plainInner, 0, padded, 0, plainInner.length);
        padded[padded.length - 1] = (byte) padLen;

        byte[] iv = randomBytes(blockSize);
        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(skEi, "AES"), new IvParameterSpec(iv));
        byte[] enc = cipher.doFinal(padded);
        return concat(iv, enc);
    }

    public static byte[] decryptSkPayload(byte[] skEr, byte[] ivAndCipher) throws GeneralSecurityException {
        if (ivAndCipher.length < 32 || (ivAndCipher.length - 16) % 16 != 0) {
            throw new IllegalArgumentException("Invalid SK payload length: " + ivAndCipher.length);
        }
        byte[] iv = Arrays.copyOfRange(ivAndCipher, 0, 16);
        byte[] cipherBytes = Arrays.copyOfRange(ivAndCipher, 16, ivAndCipher.length);
        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(skEr, "AES"), new IvParameterSpec(iv));
        byte[] padded = cipher.doFinal(cipherBytes);
        int padLen = padded[padded.length - 1] & 0xFF;
        if (padLen + 1 > padded.length) {
            throw new IllegalStateException("Invalid IKEv2 pad length: " + padLen);
        }
        return Arrays.copyOf(padded, padded.length - 1 - padLen);
    }

    public static final class AkaKeys {
        public final byte[] kEncr;
        public final byte[] kAut;
        public final byte[] msk;

        public AkaKeys(byte[] kEncr, byte[] kAut, byte[] msk) {
            this.kEncr = kEncr;
            this.kAut = kAut;
            this.msk = msk;
        }
    }

    /**
     * RFC 4187 Section 7: EAP-AKA key derivation using FIPS 186-2 SHA-1 PRF.
     */
    public static AkaKeys deriveEapAkaKeys(String identity, byte[] ik, byte[] ck) throws GeneralSecurityException {
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        sha1.update(identity.getBytes(StandardCharsets.UTF_8));
        sha1.update(ik);
        sha1.update(ck);
        byte[] mk = sha1.digest(); // 20 bytes

        byte[] keyStream = fips186PrfSha1(mk, 160);
        byte[] kEncr = Arrays.copyOfRange(keyStream, 0, 16);
        byte[] kAut = Arrays.copyOfRange(keyStream, 16, 32);
        byte[] msk = Arrays.copyOfRange(keyStream, 32, 96);
        return new AkaKeys(kEncr, kAut, msk);
    }

    /**
     * RFC 5448 Section 3.3: EAP-AKA' key derivation using HMAC-SHA-256 PRF'.
     */
    public static AkaKeys deriveEapAkaPrimeKeys(String identity, byte[] ik, byte[] ck,
                                                byte[] autn, byte[] kdfInputNetName) throws GeneralSecurityException {
        byte[] netName = (kdfInputNetName != null && kdfInputNetName.length > 0)
                ? kdfInputNetName
                : "WLAN".getBytes(StandardCharsets.US_ASCII);
        byte[] sqnXorAk = Arrays.copyOf(autn, 6);

        ByteArrayOutputStream sCkIk = new ByteArrayOutputStream();
        byte[] label = "EAP-AKA'".getBytes(StandardCharsets.US_ASCII);
        sCkIk.write(label, 0, label.length);
        sCkIk.write((netName.length >> 8) & 0xFF);
        sCkIk.write(netName.length & 0xFF);
        sCkIk.write(netName, 0, netName.length);
        sCkIk.write(sqnXorAk, 0, 6);

        byte[] ckPrimeIkPrime = prfPlus(PRF_HMAC_SHA2_256, concat(ik, ck), sCkIk.toByteArray(), 32);
        byte[] ckPrime = Arrays.copyOfRange(ckPrimeIkPrime, 0, 16);
        byte[] ikPrime = Arrays.copyOfRange(ckPrimeIkPrime, 16, 32);

        byte[] sMk = concat(label, identity.getBytes(StandardCharsets.UTF_8));
        byte[] mk = prfPlus(PRF_HMAC_SHA2_256, concat(ikPrime, ckPrime), sMk, 208);

        byte[] kEncr = Arrays.copyOfRange(mk, 0, 16);
        byte[] kAut = Arrays.copyOfRange(mk, 16, 48);
        // bytes 48..80 = K_re
        byte[] msk = Arrays.copyOfRange(mk, 80, 144);
        return new AkaKeys(kEncr, kAut, msk);
    }

    public static byte[] computeAtMac(boolean akaPrime, byte[] kAut, byte[] eapPacketWithZeroMac)
            throws GeneralSecurityException {
        byte[] full = hmac(akaPrime ? "HmacSHA256" : "HmacSHA1", kAut, eapPacketWithZeroMac);
        return Arrays.copyOf(full, 16);
    }

    /**
     * RFC 7296 Section 2.16: AUTH = prf(prf(MSK, "Key Pad for IKEv2"), RealMsg1 | Nr | prf(SK_pi, IDiBody))
     */
    public static byte[] computeEapIkeAuth(int prfAlg, byte[] msk, byte[] ikeSaInitReqBytes,
                                           byte[] nr, byte[] skPi, byte[] idiPayloadBody)
            throws GeneralSecurityException {
        byte[] macId = prf(prfAlg, skPi, idiPayloadBody);
        byte[] signedOctets = concat(ikeSaInitReqBytes, nr, macId);
        byte[] keyPad = prf(prfAlg, msk, "Key Pad for IKEv2".getBytes(StandardCharsets.US_ASCII));
        return prf(prfAlg, keyPad, signedOctets);
    }

    public static byte[] sha1(byte[] data) throws GeneralSecurityException {
        return MessageDigest.getInstance("SHA-1").digest(data);
    }

    public static byte[] md5(byte[] data) throws GeneralSecurityException {
        return MessageDigest.getInstance("MD5").digest(data);
    }

    public static byte[] hmacMd5(byte[] key, byte[] data) throws GeneralSecurityException {
        return hmac("HmacMD5", key, data);
    }

    public static byte[] aesCbcEncrypt(byte[] key, byte[] iv, byte[] paddedPlain) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return cipher.doFinal(paddedPlain);
    }

    public static byte[] aesCbcDecrypt(byte[] key, byte[] iv, byte[] cipherBytes) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return cipher.doFinal(cipherBytes);
    }

    public static byte[] hmac(String jceAlg, byte[] key, byte[] data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance(jceAlg);
        mac.init(new SecretKeySpec(key, jceAlg));
        return mac.doFinal(data);
    }

    // RFC 4187 Appendix A: FIPS 186-2 PRF without SHA-1 padding.
    private static byte[] fips186PrfSha1(byte[] mk, int outLen) {
        byte[] xkey = Arrays.copyOf(mk, 20);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (out.size() < outLen) {
            for (int i = 0; i < 2; i++) {
                byte[] xval = new byte[64];
                System.arraycopy(xkey, 0, xval, 0, 20);
                byte[] wi = sha1RawCompressBlock(xval);
                out.write(wi, 0, 20);

                // xkey = (1 + xkey + wi) mod 2^160
                int carry = 1;
                for (int b = 19; b >= 0; b--) {
                    int sum = (xkey[b] & 0xFF) + (wi[b] & 0xFF) + carry;
                    xkey[b] = (byte) (sum & 0xFF);
                    carry = sum >>> 8;
                }
            }
        }
        return Arrays.copyOf(out.toByteArray(), outLen);
    }

    private static byte[] sha1RawCompressBlock(byte[] block64) {
        int[] w = new int[80];
        ByteBuffer bb = ByteBuffer.wrap(block64);
        for (int i = 0; i < 16; i++) {
            w[i] = bb.getInt();
        }
        for (int t = 16; t < 80; t++) {
            int val = w[t - 3] ^ w[t - 8] ^ w[t - 14] ^ w[t - 16];
            w[t] = Integer.rotateLeft(val, 1);
        }

        int a = 0x67452301;
        int b = 0xEFCDAB89;
        int c = 0x98BADCFE;
        int d = 0x10325476;
        int e = 0xC3D2E1F0;

        for (int t = 0; t < 80; t++) {
            int f;
            int k;
            if (t < 20) {
                f = (b & c) | ((~b) & d);
                k = 0x5A827999;
            } else if (t < 40) {
                f = b ^ c ^ d;
                k = 0x6ED9EBA1;
            } else if (t < 60) {
                f = (b & c) | (b & d) | (c & d);
                k = 0x8F1BBCDC;
            } else {
                f = b ^ c ^ d;
                k = 0xCA62C1D6;
            }
            int temp = Integer.rotateLeft(a, 5) + f + e + k + w[t];
            e = d;
            d = c;
            c = Integer.rotateLeft(b, 30);
            b = a;
            a = temp;
        }

        ByteBuffer res = ByteBuffer.allocate(20);
        res.putInt(0x67452301 + a);
        res.putInt(0xEFCDAB89 + b);
        res.putInt(0x98BADCFE + c);
        res.putInt(0x10325476 + d);
        res.putInt(0xC3D2E1F0 + e);
        return res.array();
    }

    public static byte[] concat(byte[]... parts) {
        int len = 0;
        for (byte[] p : parts) len += p.length;
        byte[] out = new byte[len];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }

    public static byte[] toFixedLength(BigInteger v, int len) {
        byte[] raw = v.toByteArray();
        if (raw.length == len) return raw;
        byte[] out = new byte[len];
        if (raw.length > len) {
            System.arraycopy(raw, raw.length - len, out, 0, len);
        } else {
            System.arraycopy(raw, 0, out, len - raw.length, raw.length);
        }
        return out;
    }
}
