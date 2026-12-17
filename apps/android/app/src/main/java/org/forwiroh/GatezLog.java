package org.forwiroh;

import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * In-app activity log for diagnosing connection problems on the device.
 *
 * Privacy rules: never record invitation URIs, policy contents, access
 * destinations/hosts, or full peer identities. Peer IDs are truncated.
 * The log lives in no-backup storage, is capped, and never leaves the
 * device unless the user explicitly copies or shares it.
 */
final class GatezLog {
    private static final int MAX_LINES = 500;
    private static final int MAX_BYTES = 256 * 1024;
    private static final ArrayDeque<String> LINES = new ArrayDeque<>();
    private static File file;
    private static boolean loaded;

    private GatezLog() { }

    static synchronized void init(Context context) {
        if (file == null) file = new File(context.getNoBackupFilesDir(), "gatez.log");
        if (loaded) return;
        loaded = true;
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] bytes = new byte[(int) Math.min(file.length(), MAX_BYTES)];
            int read = in.read(bytes);
            if (read > 0) {
                String text = new String(bytes, 0, read, StandardCharsets.UTF_8);
                for (String line : text.split("\n")) if (!line.trim().isEmpty()) push(line);
            }
        } catch (Exception ignored) { /* first run or unreadable log: start fresh */ }
    }

    static void i(String tag, String message) { add("INFO", tag, message); }
    static void w(String tag, String message) { add("WARN", tag, message); }
    static void e(String tag, String message) { add("ERROR", tag, message); }

    /** Short peer label for logs; full identities never enter the log. */
    static String peer(String id) {
        if (id == null || id.isEmpty()) return "-";
        return id.length() <= 8 ? id : id.substring(0, 8) + "…";
    }

    private static synchronized void add(String level, String tag, String message) {
        String time = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
        String safe = message == null ? "" : message.replace('\n', ' ').replace('\r', ' ');
        if (safe.length() > 300) safe = safe.substring(0, 300) + "…";
        push(time + " " + level + " [" + tag + "] " + safe);
        persist();
    }

    private static void push(String line) {
        LINES.addLast(line);
        while (LINES.size() > MAX_LINES) LINES.removeFirst();
    }

    private static void persist() {
        if (file == null) return;
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(snapshotLocked().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) { /* logging must never break networking */ }
    }

    static synchronized String snapshot() { return snapshotLocked(); }

    private static String snapshotLocked() {
        StringBuilder builder = new StringBuilder();
        for (String line : LINES) builder.append(line).append('\n');
        return builder.toString();
    }

    /** Newest {@code count} lines, oldest first, for the on-screen preview. */
    static synchronized String tail(int count) {
        String[] all = LINES.toArray(new String[0]);
        StringBuilder builder = new StringBuilder();
        for (int i = Math.max(0, all.length - count); i < all.length; i++)
            builder.append(all[i]).append('\n');
        return builder.toString();
    }

    static synchronized void clear() {
        LINES.clear();
        if (file != null) {
            try { new FileOutputStream(file).close(); } catch (Exception ignored) { }
        }
        add("INFO", "log", "Log dibersihkan");
    }
}
