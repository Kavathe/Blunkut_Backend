package com.blinkut.checkout;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class WebhookSignature {
    private static final Pattern HEADER = Pattern.compile("t=([0-9]{1,12}),v1=([0-9a-fA-F]{64})");
    private final SecretKeySpec secret;

    public WebhookSignature(@Value("${checkout.webhook-secret}") String secret) {
        if (secret.isBlank()) throw new IllegalStateException("Set PAYMENT_WEBHOOK_SECRET");
        this.secret = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    public boolean valid(String header, byte[] body) {
        if (header == null) return false;
        var parsed = HEADER.matcher(header);
        if (!parsed.matches()) return false;
        long timestamp = Long.parseLong(parsed.group(1));
        if (Math.abs(Instant.now().getEpochSecond() - timestamp) > 300) return false;
        return MessageDigest.isEqual(digest(parsed.group(1), body), HexFormat.of().parseHex(parsed.group(2)));
    }

    String sign(byte[] body, long timestamp) {
        return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(digest(Long.toString(timestamp), body));
    }

    private byte[] digest(String timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(secret);
            mac.update((timestamp + ".").getBytes(StandardCharsets.US_ASCII));
            return mac.doFinal(body);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC initialization failed", e);
        }
    }
}
