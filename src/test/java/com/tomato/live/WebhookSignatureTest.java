package com.tomato.live;

import com.tomato.live.security.WebhookSignatureVerifier;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;

class WebhookSignatureTest {
    private final String secret = UUID.randomUUID().toString();
    private final WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(secret);
    private final long now = Instant.now().getEpochSecond();

    static String signature(String secret, long timestamp, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8));
        return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(digest);
    }

    @Test
    void signatureCoversExactUtf8BytesIncludingWhitespace() throws Exception {
        String raw = "{ \"id\": \"café\" }\n";
        String header = signature(secret, now, raw);
        verifier.verify(header, raw.getBytes(StandardCharsets.UTF_8));
        assertUnauthorized(header, raw.strip());
        assertUnauthorized(signature(UUID.randomUUID().toString(), now, raw), raw);
    }

    @Test
    void rejectsMissingMalformedOldAndFutureSignatures() throws Exception {
        assertUnauthorized(null, "{}");
        assertUnauthorized("t=1,v1=bad", "{}");
        assertUnauthorized(signature(secret, now - 360, "{}"), "{}");
        assertUnauthorized(signature(secret, now + 360, "{}"), "{}");
    }

    private void assertUnauthorized(String header, String body) {
        assertThatThrownBy(() -> verifier.verify(header, body.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> org.assertj.core.api.Assertions.assertThat(ex.getStatusCode()).isEqualTo(UNAUTHORIZED));
    }
}
