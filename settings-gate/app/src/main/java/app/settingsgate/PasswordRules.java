package app.settingsgate;

import java.util.Arrays;

final class PasswordRules {
    private PasswordRules() {}

    /** Returns a message describing what's wrong, or null if the pair is acceptable. */
    static String check(char[] a, char[] b) {
        if (a.length < Gate.MIN_PASSWORD_LENGTH) {
            return "Use at least " + Gate.MIN_PASSWORD_LENGTH + " characters.";
        }
        if (!Arrays.equals(a, b)) {
            return "The two passwords don't match.";
        }
        return null;
    }
}
