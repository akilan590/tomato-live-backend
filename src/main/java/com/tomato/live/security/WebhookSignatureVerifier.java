package com.tomato.live.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.regex.Pattern;

@Component
public class WebhookSignatureVerifier {
    private static final Pattern HEADER = Pattern.compile("t=([0-9]{1,12}), *v1=([0-9a-fA-F]{64})");
    private static final long TOLERANCE_SECONDS = 300;
    private final SecretKeySpec key;

    public WebhookSignatureVerifier(@Value("${app.payment.webhook-secret}") String secret) {
        if (secret.isBlank()) {
            throw new IllegalArgumentException("PAYMENT_WEBHOOK_SECRET must not be blank");
        }
        key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    public void verify(String header, byte[] body) {
        var match = HEADER.matcher(header == null ? "" : header);
        if (!match.matches()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Missing or malformed payment signature");
        }
        String timestamp = match.group(1);
        long age = Instant.now().getEpochSecond() - Long.parseLong(timestamp);
        if (Math.abs(age) > TOLERANCE_SECONDS) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Payment timestamp outside allowed window");
        }
        byte[] provided = HexFormat.of().parseHex(match.group(2));
        if (!MessageDigest.isEqual(sign(timestamp, body), provided)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid payment signature");
        }
    }

    private byte[] sign(String timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            mac.update((timestamp + ".").getBytes(StandardCharsets.US_ASCII));
            return mac.doFinal(body);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Cannot initialize payment signature verification", ex);
        }
    }
}
