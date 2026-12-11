package dev.studyfirst;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/** Called only on a worker thread. The verifier and a fresh random salt live in private storage. */
final class Password {
    private static byte[] derive(char[] pass, byte[] salt) throws GeneralSecurityException {
        PBEKeySpec spec = new PBEKeySpec(pass, salt, 600000, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
            Arrays.fill(pass, (char)0);
        }
    }

    static String create(char[] pass) throws GeneralSecurityException {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        return Base64.getEncoder().encodeToString(salt) + "."
                + Base64.getEncoder().encodeToString(derive(pass, salt));
    }

    static boolean verify(String value, char[] pass) throws GeneralSecurityException {
        int split = value.indexOf('.');
        if (split < 1) return false;
        return MessageDigest.isEqual(Base64.getDecoder().decode(value.substring(split + 1)),
                derive(pass, Base64.getDecoder().decode(value.substring(0, split))));
    }

    private Password() {}
}
