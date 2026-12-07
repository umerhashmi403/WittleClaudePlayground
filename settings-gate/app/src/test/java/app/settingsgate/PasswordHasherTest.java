package app.settingsgate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.Test;

/** PBKDF2-HMAC-SHA256 against the RFC 7914 section 11 test vectors (first 32 bytes). */
public class PasswordHasherTest {
    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    @Test
    public void rfc7914Vector1() throws Exception {
        assertEquals("55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc",
                hex(PasswordHasher.hash("passwd".toCharArray(),
                        "salt".getBytes(StandardCharsets.UTF_8), 1)));
    }

    @Test
    public void rfc7914Vector2() throws Exception {
        assertEquals("4ddcd8f60b98be21830cee5ef22701f9641a4418d04c0414aeff08876b34ab56",
                hex(PasswordHasher.hash("Password".toCharArray(),
                        "NaCl".getBytes(StandardCharsets.UTF_8), 80000)));
    }

    @Test
    public void matchesOnlyTheRightPassword() throws Exception {
        byte[] salt = PasswordHasher.newSalt();
        byte[] h = PasswordHasher.hash("correct horse ✓".toCharArray(), salt, 1000);
        assertTrue(PasswordHasher.matches("correct horse ✓".toCharArray(), salt, 1000, h));
        assertFalse(PasswordHasher.matches("correct horse ?".toCharArray(), salt, 1000, h));
        assertFalse(PasswordHasher.matches("correct horse ✓".toCharArray(), salt, 1001, h));
    }

    @Test
    public void passwordRules() {
        assertEquals(null, PasswordRules.check("abcdefgh".toCharArray(), "abcdefgh".toCharArray()));
        assertTrue(PasswordRules.check("short".toCharArray(), "short".toCharArray()) != null);
        assertTrue(PasswordRules.check("abcdefgh".toCharArray(), "abcdefgX".toCharArray()) != null);
    }
}
