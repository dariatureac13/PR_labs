package lanchat;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Private-message encryption.
 *
 *  - Key: PBKDF2-HMAC-SHA256(passphrase, salt, 200 000 iterations) -> 256 bits.
 *    The salt is a constant plus the chat port, so every peer of one chat derives
 *    the same key and different chats (ports) get different keys.
 *  - Cipher: AES-256-GCM, 96-bit random nonce per message, 128-bit tag.
 *    GCM is authenticated encryption: a modified datagram fails to decrypt.
 *  - The caller passes "additional authenticated data" (sender id, name, message
 *    counter and the receiver's name) which is authenticated but not encrypted.
 */
final class Crypto {
    static final int ITERATIONS = 200_000;
    static final int NONCE_BYTES = 12;
    private static final SecureRandom RNG = new SecureRandom();

    static final class Sealed {
        final byte[] iv;
        final byte[] ct; // ciphertext followed by the 16-byte GCM tag
        Sealed(byte[] iv, byte[] ct) { this.iv = iv; this.ct = ct; }
    }

    private final SecretKey key;

    Crypto(String passphrase, int chatPort) throws GeneralSecurityException {
        byte[] salt = ("lanchat-lab3-v1:" + chatPort).getBytes(StandardCharsets.UTF_8);
        PBEKeySpec spec = new PBEKeySpec(passphrase.toCharArray(), salt, ITERATIONS, 256);
        try {
            byte[] raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec).getEncoded();
            this.key = new SecretKeySpec(raw, "AES");
        } finally {
            spec.clearPassword();
        }
    }

    Sealed seal(byte[] plaintext, byte[] aad) throws GeneralSecurityException {
        byte[] iv = new byte[NONCE_BYTES];
        RNG.nextBytes(iv); // a fresh random nonce for every message
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
        c.updateAAD(aad);
        return new Sealed(iv, c.doFinal(plaintext));
    }

    /** Throws AEADBadTagException (a GeneralSecurityException) if anything was changed or the key is wrong. */
    byte[] open(byte[] iv, byte[] ct, byte[] aad) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
        c.updateAAD(aad);
        return c.doFinal(ct);
    }
}
