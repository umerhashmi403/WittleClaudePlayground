package dev.studyfirst;

import java.time.ZonedDateTime;
import java.util.Set;

/** No Android dependencies. A receipt is good for exactly one local study date. */
final class Policy {
    static final int RESET_HOUR = 4;
    static final long NEVER = Long.MIN_VALUE;

    static long day(ZonedDateTime time) {
        return time.toLocalDate().toEpochDay() - (time.getHour() < RESET_HOUR ? 1 : 0);
    }

    static boolean locked(boolean active, long finished, long today) {
        return active && finished != today;
    }

    static boolean shouldBlock(boolean locked, Set<String> targets, String pkg) {
        return locked && (pkg.equals("com.ichi2.anki") || targets.contains(pkg));
    }

    static boolean canFinish(long requestDay, long today, int due, boolean cardShown) {
        return requestDay == today && due == 0 && !cardShown;
    }

    private Policy() {}
}
