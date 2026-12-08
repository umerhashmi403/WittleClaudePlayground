package app.idlekick;

import java.util.Map;
import java.util.Objects;

/**
 * The rule itself, shared by both enforcers. Feed it what's on screen once a second and on every
 * real touch; it says whether to do nothing, show the countdown, or kick.
 *
 * Idle clock = time since the later of (last counted touch, moment the locked app came to front).
 */
final class IdleLogic {
    static final int NONE = 0, WARN = 1, KICK = 2;

    private static final long NEVER = Long.MIN_VALUE / 4; // "not yet", safe to subtract from

    /** The same app back in front within this long counts as never having left (window flicker). */
    static final long REFRONT_GRACE_MS = 5000;

    private String front;
    private long frontSince, lastTouch = NEVER, multiSince = NEVER, lastKick = NEVER;
    private String lostPkg, justKicked;
    private long lostAt = NEVER, lostFrontSince;

    // Result of the last step()
    int action;
    String pkg;
    String reason;
    long secsLeft;

    void touched(long now) {
        lastTouch = now;
    }

    void reset(long now) {
        setFront(null, now);
        multiSince = NEVER;
        action = NONE;
    }

    /**
     * @param top           package of the top-most full app window/activity (null if unknown)
     * @param visibleTarget a locked package visible anywhere on screen, or null
     * @param otherApp      another (non-system) app is sharing the screen
     */
    void step(long now, Map<String, Integer> lim, String top, String visibleTarget, boolean otherApp) {
        action = NONE;
        setFront(top != null && lim.containsKey(top) ? top : null, now);

        // Locked app sharing the screen (split screen / pop-up view / another app's PiP) for 3s+.
        if (visibleTarget != null && otherApp) {
            if (multiSince == NEVER) multiSince = now;
            if (now - multiSince >= 3000 && now - lastKick >= 3000) {
                kick(now, visibleTarget, "it can't share the screen while a rule is running");
                return;
            }
        } else {
            multiSince = NEVER;
        }

        if (front == null) return;
        Integer secs = lim.get(front);
        if (secs == null) return;
        long limitMs = secs * 1000L;
        long idle = now - Math.max(lastTouch, frontSince);
        long warnMs = Math.min(10_000L, limitMs / 3);
        if (idle >= limitMs) {
            if (now - lastKick >= 1500) kick(now, front, "no touch for " + secs + "s");
        } else if (limitMs - idle <= warnMs) {
            action = WARN;
            pkg = front;
            secsLeft = (limitMs - idle + 999) / 1000;
        }
    }

    private void kick(long now, String p, String why) {
        action = KICK;
        pkg = p;
        reason = why;
        lastKick = now;
        justKicked = p; // a kick ends the visit: reopening starts a fresh idle window
    }

    private void setFront(String p, long now) {
        if (Objects.equals(p, front)) return;
        if (front != null) {               // leaving `front`: remember it for the grace period,
            if (front.equals(justKicked)) {  // unless it was kicked
                lostPkg = null;
            } else {
                lostPkg = front;
                lostAt = now;
                lostFrontSince = frontSince;
            }
            justKicked = null;
        }
        front = p;
        // A window-list blip (transition, dialog, lock-screen flicker) mustn't restart the clock:
        // the API 36 emulator showed the app vanishing from the list for ~2s at a time.
        if (p != null && p.equals(lostPkg) && now - lostAt <= REFRONT_GRACE_MS) {
            frontSince = lostFrontSince;
        } else {
            frontSince = now;
        }
    }
}
