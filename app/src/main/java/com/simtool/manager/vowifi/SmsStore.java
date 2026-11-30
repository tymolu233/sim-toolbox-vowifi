package com.simtool.manager.vowifi;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Simple local JSON persistence for VoWiFi SMS messages in app internal filesDir.
 */
public final class SmsStore {

    public static final class SmsItem {
        public final boolean incoming;
        public final String peer;
        public final String time;
        public final String text;

        public SmsItem(boolean incoming, String peer, String time, String text) {
            this.incoming = incoming;
            this.peer = peer;
            this.time = time;
            this.text = text;
        }
    }

    private static final String FILE_NAME = "vowifi_sms.json";

    private SmsStore() {}

    public static synchronized List<SmsItem> loadAll(Context ctx) {
        List<SmsItem> list = new ArrayList<>();
        File f = new File(ctx.getFilesDir(), FILE_NAME);
        if (!f.exists()) return list;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
            JSONArray arr = new JSONArray(new String(bos.toByteArray(), StandardCharsets.UTF_8));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                list.add(new SmsItem(
                        o.optBoolean("in", true),
                        o.optString("peer", ""),
                        o.optString("time", ""),
                        o.optString("text", "")));
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    public static synchronized void add(Context ctx, SmsItem item) {
        List<SmsItem> list = loadAll(ctx);
        list.add(0, item);
        if (list.size() > 100) {
            list = new ArrayList<>(list.subList(0, 100));
        }
        save(ctx, list);
    }

    public static synchronized void clear(Context ctx) {
        save(ctx, new ArrayList<>());
    }

    public static String nowString() {
        return new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
    }

    private static void save(Context ctx, List<SmsItem> list) {
        try {
            JSONArray arr = new JSONArray();
            for (SmsItem item : list) {
                JSONObject o = new JSONObject();
                o.put("in", item.incoming);
                o.put("peer", item.peer);
                o.put("time", item.time);
                o.put("text", item.text);
                arr.put(o);
            }
            File f = new File(ctx.getFilesDir(), FILE_NAME);
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(arr.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
    }
}
