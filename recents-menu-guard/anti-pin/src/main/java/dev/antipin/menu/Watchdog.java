package dev.antipin.menu;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;

/**
 * Runs on its own thread while detailed diagnostics are on.
 *
 * Every 200 ms it pings the main thread. If the ping is not answered, the main
 * thread is stuck: it logs the main thread's stack and the guard's current step
 * (at 0.4 s, 1.5 s and 4 s into the stall). If the watchdog itself wakes up
 * late, the whole process was not running (for example, frozen by the system);
 * uptime does not advance in deep sleep, so screen-off sleep does not count.
 * Once a minute it logs a state snapshot and the minute's statistics.
 */
final class Watchdog {
    private static final long TICK = 200;
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread thread;
    private Handler background;
    private volatile long pingAt;
    private volatile boolean pending;
    private long expected;
    private long lastSnapshot;
    private int samples;

    Watchdog(Context context) {
        this.context = context.getApplicationContext();
    }

    private final Runnable pong = () -> {
        long stalled = SystemClock.uptimeMillis() - pingAt;
        pending = false;
        if (stalled >= 400) Diag.log("stall", "main thread free again after " + stalled + " ms");
    };

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            long now = SystemClock.uptimeMillis();
            long late = now - expected;
            if (expected != 0 && late >= 500) {
                Diag.log("pause", "whole process was not running for about " + late
                        + " ms (watchdog thread woke late; screen-off sleep excluded)");
            }
            if (pending) {
                long stalled = now - pingAt;
                if ((samples == 0 && stalled >= 400) || (samples == 1 && stalled >= 1500)
                        || (samples == 2 && stalled >= 4000)) {
                    samples++;
                    Thread mainThread = Looper.getMainLooper().getThread();
                    StringBuilder stack = new StringBuilder();
                    StackTraceElement[] frames = mainThread.getStackTrace();
                    for (int i = 0; i < Math.min(28, frames.length); i++) {
                        stack.append("\n    at ").append(frames[i]);
                    }
                    Diag.log("stall", "main thread stuck for " + stalled + " ms (thread state "
                            + mainThread.getState() + "); guard step: " + Diag.op + " (for "
                            + (now - Diag.opSince) + " ms); foreground app: " + Diag.foreground + stack);
                }
            } else {
                samples = 0;
                pending = true;
                pingAt = now;
                main.post(pong);
            }
            if (lastSnapshot == 0 || now - lastSnapshot >= 60_000) {
                lastSnapshot = now;
                try {
                    Diag.log("snapshot", Diag.snapshot(context));
                } catch (RuntimeException e) {
                    Diag.log("snapshot", "failed: " + e);
                }
                Diag.log("minute", Diag.drainStats());
            }
            expected = now + TICK;
            background.postDelayed(this, TICK);
        }
    };

    void start() {
        if (thread != null) return;
        thread = new HandlerThread("guard-watchdog");
        thread.start();
        background = new Handler(thread.getLooper());
        expected = 0;
        lastSnapshot = 0;
        pending = false;
        background.post(tick);
        Diag.log("diag", "watchdog started");
    }

    void stop() {
        if (thread == null) return;
        background.removeCallbacksAndMessages(null);
        thread.quitSafely();
        thread = null;
        main.removeCallbacks(pong);
        Diag.log("diag", "watchdog stopped");
    }
}
