package app.settingsgate;

import android.os.SystemClock;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * PBKDF2-HMAC-SHA256 (RFC 8018). The password itself is never written anywhere;
 * only a random salt, an iteration count and the derived 256-bit hash are stored.
 *
 * Implemented directly on top of Mac so the result does not depend on which
 * security provider a given phone ships for SecretKeyFactory.
 */
final class PasswordHasher {
    static final int SALT_BYTES = 16;
    static final int HASH_BYTES = 32;
    /** Floor and ceiling for the work factor chosen by {@link #calibrate()}. */
    static final int MIN_ITERATIONS = 200_000;
    static final int MAX_ITERATIONS = 2_000_000;
    /** Target time for one password check on this phone. */
    private static final long TARGET_MS = 800;

    private PasswordHasher() {}

    static byte[] newSalt() {
        byte[] salt = new byte[SALT_BYTES];
        new SecureRandom().nextBytes(salt);
        return salt;
    }

    /** Picks an iteration count that takes roughly TARGET_MS on this device. */
    static int calibrate() {
        try {
            byte[] salt = newSalt();
            char[] probe = "calibration-probe".toCharArray();
            int probeIters = 50_000;
            long t0 = SystemClock.elapsedRealtime();
            hash(probe, salt, probeIters);
            long dt = Math.max(1, SystemClock.elapsedRealtime() - t0);
            long iters = probeIters * TARGET_MS / dt;
            return (int) Math.max(MIN_ITERATIONS, Math.min(MAX_ITERATIONS, iters));
        } catch (GeneralSecurityException e) {
            return MIN_ITERATIONS;
        }
    }

    static byte[] hash(char[] password, byte[] salt, int iterations)
            throws GeneralSecurityException {
        byte[] pw = toUtf8(password);
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            // HMAC accepts any key length; an empty password is rejected earlier.
            mac.init(new SecretKeySpec(pw, "HmacSHA256"));
            // HASH_BYTES == HMAC-SHA256 output size, so exactly one block (i = 1).
            mac.update(salt);
            mac.update(new byte[] {0, 0, 0, 1});
            byte[] u = mac.doFinal();
            byte[] t = u.clone();
            for (int i = 1; i < iterations; i++) {
                u = mac.doFinal(u);
                for (int j = 0; j < t.length; j++) {
                    t[j] ^= u[j];
                }
            }
            return t;
        } finally {
            Arrays.fill(pw, (byte) 0);
        }
    }

    static boolean matches(char[] password, byte[] salt, int iterations, byte[] expected)
            throws GeneralSecurityException {
        byte[] actual = hash(password, salt, iterations);
        try {
            return MessageDigest.isEqual(actual, expected); // constant-time
        } finally {
            Arrays.fill(actual, (byte) 0);
        }
    }

    private static byte[] toUtf8(char[] chars) {
        ByteBuffer bb = StandardCharsets.UTF_8.encode(CharBuffer.wrap(chars));
        byte[] out = new byte[bb.remaining()];
        bb.get(out);
        if (bb.hasArray()) {
            Arrays.fill(bb.array(), (byte) 0);
        }
        return out;
    }
}
