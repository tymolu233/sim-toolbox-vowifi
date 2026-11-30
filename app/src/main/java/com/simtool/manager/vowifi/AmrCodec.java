package com.simtool.manager.vowifi;

import android.media.MediaCodec;
import android.media.MediaCodecList;
import android.media.MediaFormat;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Pure-Java AMR-NB / AMR-WB encoder & decoder backed by Android's built-in MediaCodec (zero NDK).
 */
public final class AmrCodec implements AutoCloseable {

    private final MediaCodec encoder;
    private final MediaCodec decoder;
    private long encodeTimeUs = 0;
    private long decodeTimeUs = 0;

    public static boolean isSupported(boolean wide) {
        try {
            String mime = wide ? "audio/amr-wb" : "audio/3gpp";
            MediaFormat fmt = MediaFormat.createAudioFormat(mime, wide ? 16000 : 8000, 1);
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            return list.findEncoderForFormat(fmt) != null && list.findDecoderForFormat(fmt) != null;
        } catch (Exception ignored) {
            return false;
        }
    }

    public AmrCodec(boolean wide, int bitrate) throws IOException {
        String mime = wide ? "audio/amr-wb" : "audio/3gpp";
        MediaCodec enc = MediaCodec.createEncoderByType(mime);
        MediaCodec dec = null;
        try {
            dec = MediaCodec.createDecoderByType(mime);
            MediaFormat fmt = MediaFormat.createAudioFormat(mime, wide ? 16000 : 8000, 1);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            enc.start();
            dec.configure(fmt, null, null, 0);
            dec.start();
            this.encoder = enc;
            this.decoder = dec;
        } catch (Exception e) {
            try { enc.release(); } catch (Exception ignored) {}
            if (dec != null) {
                try { dec.release(); } catch (Exception ignored) {}
            }
            throw new IOException("AMR codec init failed (" + mime + "): " + e.getMessage(), e);
        }
    }

    public byte[] encode(short[] pcm) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(pcm.length * 2).order(ByteOrder.nativeOrder());
        buf.asShortBuffer().put(pcm);
        byte[] out = process(encoder, buf.array(), encodeTimeUs);
        encodeTimeUs += 20000L;
        return out;
    }

    public short[] decode(byte[] amrFrame) throws IOException {
        byte[] raw = process(decoder, amrFrame, decodeTimeUs);
        decodeTimeUs += 20000L;
        short[] pcm = new short[raw.length / 2];
        ByteBuffer.wrap(raw).order(ByteOrder.nativeOrder()).asShortBuffer().get(pcm);
        return pcm;
    }

    private static byte[] process(MediaCodec codec, byte[] inputBytes, long ptsUs) throws IOException {
        int inIdx = codec.dequeueInputBuffer(100000L);
        if (inIdx < 0) throw new IOException("AMR MediaCodec input timeout");
        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
        if (inBuf == null) throw new IOException("AMR MediaCodec null input buffer");
        inBuf.clear();
        inBuf.put(inputBytes);
        codec.queueInputBuffer(inIdx, 0, inputBytes.length, ptsUs, 0);

        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        for (int tries = 0; tries < 10; tries++) {
            int outIdx = codec.dequeueOutputBuffer(info, 10000L);
            if (outIdx >= 0) {
                try {
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) continue;
                    ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                    if (outBuf == null) throw new IOException("AMR MediaCodec null output buffer");
                    outBuf.position(info.offset);
                    outBuf.limit(info.offset + info.size);
                    byte[] result = new byte[info.size];
                    outBuf.get(result);
                    return result;
                } finally {
                    codec.releaseOutputBuffer(outIdx, false);
                }
            }
        }
        throw new IOException("AMR MediaCodec output timeout");
    }

    @Override
    public void close() {
        try { encoder.stop(); } catch (Exception ignored) {}
        try { encoder.release(); } catch (Exception ignored) {}
        try { decoder.stop(); } catch (Exception ignored) {}
        try { decoder.release(); } catch (Exception ignored) {}
    }
}
