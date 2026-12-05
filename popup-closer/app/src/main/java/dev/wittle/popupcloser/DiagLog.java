package dev.wittle.popupcloser;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Small file-backed log plus "last seen / last failed" window dumps, so they can be shared from the app. */
public final class DiagLog {
    public static final String TAG = "PopupCloser";
    private static final int MAX_LINES = 400;
    private static final Object LOCK = new Object();
    private static final SimpleDateFormat TIME = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    private DiagLog() {}

    private static File logFile(Context c) { return new File(c.getFilesDir(), "log.txt"); }

    private static File dumpDir(Context c) {
        File d = new File(c.getFilesDir(), "dumps");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    public static void log(Context c, String msg) {
        Log.i(TAG, msg);
        if (c == null) return;
        String line = TIME.format(new Date()) + "  " + msg.replace('\n', ' ') + "\n";
        synchronized (LOCK) {
            File f = logFile(c);
            try (FileOutputStream out = new FileOutputStream(f, true)) {
                out.write(line.getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                Log.w(TAG, "log write failed", e);
            }
            if (f.length() > 120_000) trim(f);
        }
    }

    private static void trim(File f) {
        try {
            List<String> lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
            if (lines.size() <= MAX_LINES) return;
            List<String> keep = new ArrayList<>(lines.subList(lines.size() - MAX_LINES, lines.size()));
            Files.write(f.toPath(), keep, StandardCharsets.UTF_8);
        } catch (IOException e) {
            Log.w(TAG, "log trim failed", e);
        }
    }

    public static String readLog(Context c, int lastLines) {
        synchronized (LOCK) {
            try {
                List<String> lines = Files.readAllLines(logFile(c).toPath(), StandardCharsets.UTF_8);
                int from = Math.max(0, lines.size() - lastLines);
                StringBuilder sb = new StringBuilder();
                for (int i = lines.size() - 1; i >= from; i--) sb.append(lines.get(i)).append('\n'); // newest first
                return sb.toString();
            } catch (IOException e) {
                return "(log empty)";
            }
        }
    }

    public static void clear(Context c) {
        synchronized (LOCK) {
            //noinspection ResultOfMethodCallIgnored
            logFile(c).delete();
            File[] files = dumpDir(c).listFiles();
            if (files != null) for (File f : files) //noinspection ResultOfMethodCallIgnored
                f.delete();
        }
    }

    /** Overwrites dumps/{name}.txt. */
    public static void dump(Context c, String name, String text) {
        Log.i(TAG, "DUMP " + name + " (" + text.length() + " chars)");
        // Also mirror to logcat in chunks so CI can collect it.
        for (int i = 0; i < text.length(); i += 3000) {
            Log.d(TAG + "Dump", name + ": " + text.substring(i, Math.min(text.length(), i + 3000)));
        }
        synchronized (LOCK) {
            File f = new File(dumpDir(c), name + ".txt");
            String header = "# " + name + " at " + TIME.format(new Date()) + "\n";
            try {
                Files.write(f.toPath(), (header + text).getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                Log.w(TAG, "dump write failed", e);
            }
        }
    }

    /** Everything worth sending for a bug report: device info, the log and all dumps. */
    public static String report(Context c) {
        StringBuilder sb = new StringBuilder();
        sb.append("Pop-up Closer diagnostics\n")
                .append("device=").append(android.os.Build.MANUFACTURER).append(' ').append(android.os.Build.MODEL)
                .append(" sdk=").append(android.os.Build.VERSION.SDK_INT)
                .append(" release=").append(android.os.Build.VERSION.RELEASE)
                .append(" display=").append(android.os.Build.DISPLAY).append("\n\n");
        sb.append("== log (newest first) ==\n").append(readLog(c, 200)).append('\n');
        synchronized (LOCK) {
            File[] files = dumpDir(c).listFiles();
            if (files != null) {
                for (File f : files) {
                    try {
                        sb.append("== ").append(f.getName()).append(" ==\n")
                                .append(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8)).append('\n');
                    } catch (IOException ignored) { }
                }
            }
        }
        return sb.toString();
    }
}
