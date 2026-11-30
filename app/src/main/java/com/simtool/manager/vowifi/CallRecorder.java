package com.simtool.manager.vowifi;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * Pure-Java dual-side (local mic + remote voice) 16-bit PCM WAV call recorder.
 * Saves locally in app external storage (zero permissions) and also exports a copy
 * to Music/SIMToolCallRecords via MediaStore on Android 10+.
 */
public final class CallRecorder {

    private static final String PREF_NAME = "simtool_call";
    private static final String KEY_AUTO_RECORD = "auto_record_enabled";
    private static final String DIR_NAME = "CallRecordings";

    private final Context context;
    private final int sampleRate;
    private final File outFile;
    private final RandomAccessFile raf;
    private final ArrayBlockingQueue<short[]> txQueue = new ArrayBlockingQueue<>(32);

    private long dataBytes = 0L;
    private volatile boolean closed = false;

    public static boolean isAutoRecordEnabled(Context ctx) {
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        return sp.getBoolean(KEY_AUTO_RECORD, true);
    }

    public static void setAutoRecordEnabled(Context ctx, boolean enabled) {
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        sp.edit().putBoolean(KEY_AUTO_RECORD, enabled).apply();
    }

    public static File getRecordingsDir(Context ctx) {
        File dir = ctx.getApplicationContext().getExternalFilesDir(DIR_NAME);
        if (dir == null) {
            dir = new File(ctx.getApplicationContext().getFilesDir(), DIR_NAME);
        }
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    public static List<File> listRecordings(Context ctx) {
        File dir = getRecordingsDir(ctx);
        File[] files = dir.listFiles((d, name) -> name.toLowerCase(Locale.US).endsWith(".wav"));
        List<File> list = new ArrayList<>();
        if (files != null) {
            Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            list.addAll(Arrays.asList(files));
        }
        return list;
    }

    public static boolean deleteRecording(File file) {
        return file != null && file.exists() && file.delete();
    }

    public CallRecorder(Context ctx, String peer, int sampleRate) throws IOException {
        this.context = ctx.getApplicationContext();
        this.sampleRate = sampleRate;
        File dir = getRecordingsDir(this.context);
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String cleanPeer = (peer == null || peer.trim().isEmpty())
                ? "unknown"
                : peer.replaceAll("[^0-9A-Za-z+_-]", "");
        if (cleanPeer.isEmpty()) cleanPeer = "unknown";
        this.outFile = new File(dir, "CALL_" + ts + "_" + cleanPeer + ".wav");
        this.raf = new RandomAccessFile(outFile, "rw");
        writeWavHeader(raf, sampleRate, 0);
    }

    public String getFileName() {
        return outFile.getName();
    }

    public void feedTx(short[] pcm) {
        if (closed || pcm == null || pcm.length == 0) return;
        short[] copy = Arrays.copyOf(pcm, pcm.length);
        if (!txQueue.offer(copy)) {
            txQueue.poll();
            txQueue.offer(copy);
        }
    }

    public synchronized void feedRxAndWrite(short[] rxPcm) {
        if (closed || rxPcm == null || rxPcm.length == 0) return;
        short[] txPcm = txQueue.poll();
        byte[] bytes = new byte[rxPcm.length * 2];
        for (int i = 0; i < rxPcm.length; i++) {
            int txVal = (txPcm != null && i < txPcm.length) ? txPcm[i] : 0;
            int mixed = rxPcm[i] + txVal;
            if (mixed > 32767) mixed = 32767;
            else if (mixed < -32768) mixed = -32768;
            bytes[i * 2] = (byte) (mixed & 0xFF);
            bytes[i * 2 + 1] = (byte) ((mixed >> 8) & 0xFF);
        }
        try {
            raf.write(bytes);
            dataBytes += bytes.length;
        } catch (IOException ignored) {
        }
    }

    public synchronized void stopAndFinalize() {
        if (closed) return;
        closed = true;
        try {
            if (dataBytes > 0) {
                raf.seek(0);
                writeWavHeader(raf, sampleRate, dataBytes);
            }
            raf.close();
        } catch (IOException ignored) {
        }
        if (dataBytes == 0) {
            outFile.delete();
            return;
        }
        exportToMediaStoreQuietly();
    }

    private void exportToMediaStoreQuietly() {
        if (Build.VERSION.SDK_INT < 29) return;
        try {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Audio.Media.DISPLAY_NAME, outFile.getName());
            cv.put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav");
            cv.put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/SIMToolCallRecords");
            cv.put(MediaStore.Audio.Media.IS_PENDING, 1);
            ContentResolver cr = context.getContentResolver();
            Uri uri = cr.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) return;
            try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(outFile));
                 OutputStream out = cr.openOutputStream(uri)) {
                if (out != null) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                }
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Audio.Media.IS_PENDING, 0);
            cr.update(uri, done, null, null);
        } catch (Throwable ignored) {
        }
    }

    private static void writeWavHeader(RandomAccessFile raf, int sampleRate, long dataLen) throws IOException {
        int channels = 1;
        int bitsPerSample = 16;
        int byteRate = sampleRate * channels * bitsPerSample / 8;
        int blockAlign = channels * bitsPerSample / 8;
        long chunkSize = 36L + dataLen;

        byte[] hdr = new byte[44];
        hdr[0] = 'R'; hdr[1] = 'I'; hdr[2] = 'F'; hdr[3] = 'F';
        putLe32(hdr, 4, chunkSize);
        hdr[8] = 'W'; hdr[9] = 'A'; hdr[10] = 'V'; hdr[11] = 'E';
        hdr[12] = 'f'; hdr[13] = 'm'; hdr[14] = 't'; hdr[15] = ' ';
        putLe32(hdr, 16, 16);
        putLe16(hdr, 20, 1); // PCM
        putLe16(hdr, 22, channels);
        putLe32(hdr, 24, sampleRate);
        putLe32(hdr, 28, byteRate);
        putLe16(hdr, 32, blockAlign);
        putLe16(hdr, 34, bitsPerSample);
        hdr[36] = 'd'; hdr[37] = 'a'; hdr[38] = 't'; hdr[39] = 'a';
        putLe32(hdr, 40, dataLen);
        raf.write(hdr);
    }

    private static void putLe16(byte[] b, int off, int val) {
        b[off] = (byte) (val & 0xFF);
        b[off + 1] = (byte) ((val >> 8) & 0xFF);
    }

    private static void putLe32(byte[] b, int off, long val) {
        b[off] = (byte) (val & 0xFF);
        b[off + 1] = (byte) ((val >> 8) & 0xFF);
        b[off + 2] = (byte) ((val >> 16) & 0xFF);
        b[off + 3] = (byte) ((val >> 24) & 0xFF);
    }
}
