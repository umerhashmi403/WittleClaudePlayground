package dev.studyfirst;

import java.text.Normalizer;
import java.time.ZonedDateTime;
import java.util.Locale;

/** Pure clock, scoring and edit-rule logic. */
final class Policy {
    static final int RESET_HOUR = 4;
    static final long NEVER = Long.MIN_VALUE;
    static final int PRACTICE = 1, WINDOW = 2, PASSWORD = 4;
    // Each bit in a clause is necessary. Any enabled clause can grant access.
    static final String[] LABELS = {"", "Daily goal", "Schedule", "Daily goal + schedule",
            "Password", "Daily goal + password", "Schedule + password", "All three"};
    static final int DEFAULT_RULES = 1 << PRACTICE;

    static long day(ZonedDateTime time) {
        return time.toLocalDate().toEpochDay() - (time.getHour() < RESET_HOUR ? 1 : 0);
    }

    static boolean locked(boolean active, long finished, long today) {
        return active && finished != today;
    }

    static boolean canFinish(long requestDay, long today, int due, boolean cardShown) {
        return requestDay == today && due == 0 && !cardShown;
    }

    static boolean meets(int correct, int total, int percent) {
        return percent >= 0 && percent <= 100 && correct >= 0 && correct <= total
                && (long)correct * 100 >= (long)total * percent;
    }

    static boolean allows(int rules, boolean achieved, boolean inWindow, boolean authenticated) {
        int satisfied = (achieved ? PRACTICE : 0) | (inWindow ? WINDOW : 0)
                | (authenticated ? PASSWORD : 0);
        for (int clause = 1; clause <= 7; clause++) {
            if ((rules & (1 << clause)) != 0 && (clause & satisfied) == clause) return true;
        }
        return false;
    }

    static boolean uses(int rules, int flag) {
        for (int i = 1; i <= 7; i++)
            if ((rules & (1 << i)) != 0 && (i & flag) != 0) return true;
        return false;
    }

    static boolean redundant(int rules) {
        for (int i = 1; i <= 7; i++) for (int j = 1; j <= 7; j++)
            if (i != j && (rules & (1 << i)) != 0 && (rules & (1 << j)) != 0
                    && (i & j) == i) return true;
        return false;
    }

    static boolean inWindow(int days, int start, int end, ZonedDateTime now) {
        int minute = 60 * now.getHour() + now.getMinute();
        int weekday = now.getDayOfWeek().getValue() - 1;  // Monday = bit zero
        if (start == end) return false;
        if (start < end) {
            if (minute < start || minute >= end) return false;
        } else if (minute < end) weekday = (weekday + 6) % 7; // before midnight's start day
        else if (minute < start) return false;
        return (days & (1 << weekday)) != 0;
    }

    static String normalized(String answer) {
        return Normalizer.normalize(answer, Normalizer.Form.NFC).replaceAll("[\\s\\p{Z}]+", " ")
                .trim().toLowerCase(Locale.ROOT);
    }

    static boolean matches(String expected, String entered) {
        String key = normalized(expected);
        return !key.isEmpty() && key.equals(normalized(entered));
    }

    private Policy() {}
}
