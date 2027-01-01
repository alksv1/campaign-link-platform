package com.alksv1.campaignlink.shortlink.service.impl;

import com.alksv1.campaignlink.common.util.ShortCodeValidator;
import com.alksv1.campaignlink.shortlink.service.ShortCodeGenerator;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Objects;

@Component
public class Sha256Base62ShortCodeGenerator implements ShortCodeGenerator {

    private static final int SALT_BYTES = 16;

    private final SecureRandom secureRandom = new SecureRandom();

    @Override
    public String generate(String seed, String targetUrl) {
        byte[] saltBytes = new byte[SALT_BYTES];
        secureRandom.nextBytes(saltBytes);
        return generate(seed, targetUrl, HexFormat.of().formatHex(saltBytes));
    }

    @Override
    public String generate(String seed, String targetUrl, String salt) {
        Objects.requireNonNull(seed, "seed must not be null");
        Objects.requireNonNull(targetUrl, "targetUrl must not be null");
        Objects.requireNonNull(salt, "salt must not be null");

        MessageDigest digest = createSha256Digest();
        updateLengthPrefixed(digest, seed);
        updateLengthPrefixed(digest, targetUrl);
        updateLengthPrefixed(digest, salt);
        byte[] hash = digest.digest();

        long value = ByteBuffer.wrap(hash, 0, Long.BYTES).getLong();
        return encodeBase62(value);
    }

    private static MessageDigest createSha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable", exception);
        }
    }

    private static void updateLengthPrefixed(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }

    private static String encodeBase62(long unsignedValue) {
        char[] chars = new char[ShortCodeValidator.SHORT_CODE_LENGTH];
        long remaining = unsignedValue;
        long base = ShortCodeValidator.BASE62_ALPHABET.length();
        for (int i = ShortCodeValidator.SHORT_CODE_LENGTH - 1; i >= 0; i--) {
            int index = (int) Long.remainderUnsigned(remaining, base);
            chars[i] = ShortCodeValidator.BASE62_ALPHABET.charAt(index);
            remaining = Long.divideUnsigned(remaining, base);
        }
        return new String(chars);
    }
}
