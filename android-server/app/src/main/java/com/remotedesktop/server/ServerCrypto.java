package com.remotedesktop.server;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * AES-256-GCM sealing for server->client packets. Key derivation and wire
 * layout match linux-server/src/crypto.cpp and android-viewer Crypto.java:
 * payload = [12-byte nonce][ciphertext][16-byte tag], key = SHA-256(PSK).
 */
public final class ServerCrypto {
    private static final String PSK = "remote-desktop-psk-2026";
    private static final String TRANSFORM = "AES/GCM/NoPadding";

    private final SecretKeySpec key;
    private final byte[] noncePrefix = new byte[4];
    private final AtomicLong counter = new AtomicLong(0);
    private final ThreadLocal<Cipher> cipher = new ThreadLocal<Cipher>() {
        @Override
        protected Cipher initialValue() {
            try {
                return Cipher.getInstance(TRANSFORM);
            } catch (Exception e) {
                return null;
            }
        }
    };

    public ServerCrypto() {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(PSK.getBytes("UTF-8"));
            key = new SecretKeySpec(digest, "AES");
        } catch (Exception e) {
            throw new RuntimeException("key derivation failed", e);
        }
        new SecureRandom().nextBytes(noncePrefix);
    }

    /** Seal data[offset..offset+len) into nonce||ciphertext||tag. */
    public byte[] seal(byte[] data, int offset, int len) {
        Cipher c = cipher.get();
        if (c == null) return null;
        try {
            long n = counter.getAndIncrement();
            byte[] nonce = new byte[Proto.NONCE_SIZE];
            for (int i = 0; i < 8; i++) {
                nonce[i] = (byte) ((n >>> (i * 8)) & 0xFF);
            }
            System.arraycopy(noncePrefix, 0, nonce, 8, 4);
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(Proto.TAG_SIZE * 8, nonce));
            byte[] cipherAndTag = c.doFinal(data, offset, len);
            byte[] out = new byte[Proto.NONCE_SIZE + cipherAndTag.length];
            System.arraycopy(nonce, 0, out, 0, Proto.NONCE_SIZE);
            System.arraycopy(cipherAndTag, 0, out, Proto.NONCE_SIZE, cipherAndTag.length);
            return out;
        } catch (Exception e) {
            return null;
        }
    }
}
