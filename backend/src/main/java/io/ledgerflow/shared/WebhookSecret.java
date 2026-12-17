package io.ledgerflow.shared;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** A shared secret of the Standard Webhooks scheme, and the signature it produces: see ADR 0011. */
public final class WebhookSecret {

    private static final String PREFIX = "whsec_";
    private static final String HMAC = "HmacSHA256";

    private final SecretKeySpec key;
    private final String keyId;

    private WebhookSecret(byte[] secret) {
        this.key = new SecretKeySpec(secret, HMAC);
        this.keyId = fingerprint(secret);
    }

    public static WebhookSecret parse(String text) {
        byte[] secret = null;
        if (text != null && text.startsWith(PREFIX)) {
            try {
                secret = Base64.getDecoder().decode(text.substring(PREFIX.length()));
            } catch (IllegalArgumentException e) {
                // Reported below. The original message would contain a character of the secret.
            }
        }
        if (secret == null || secret.length < 24 || secret.length > 64) {
            throw new IllegalArgumentException("A webhook secret must be whsec_ followed by 24 to 64 bytes in base64");
        }
        return new WebhookSecret(secret);
    }

    /** The signature over id, time and body, with its version: {@code v1,<base64>}. */
    public String sign(String id, long timestamp, byte[] body) {
        try {
            var mac = Mac.getInstance(HMAC); // not thread-safe, so a new one each time
            mac.init(key);
            mac.update((id + "." + timestamp + ".").getBytes(US_ASCII));
            return "v1," + Base64.getEncoder().encodeToString(mac.doFinal(body));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Every Java platform must support " + HMAC, e);
        }
    }

    /** Names the key in records and logs. Part of a hash of a random secret, so it does not reveal the secret. */
    public String keyId() {
        return keyId;
    }

    private static String fingerprint(byte[] secret) {
        try {
            var hash = MessageDigest.getInstance("SHA-256").digest(secret);
            return HexFormat.of().formatHex(hash, 0, 6);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Every Java platform must support SHA-256", e);
        }
    }

    @Override
    public String toString() {
        return "WebhookSecret[" + keyId + "]";
    }
}
