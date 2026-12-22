package com.tomato.live.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.BadJwtException;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtServiceTest {
    @Test
    void rejectsExpiredTokenEvenWithValidSignature() throws Exception {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        JwtService service = new JwtService(Base64.getEncoder().encodeToString(key), Duration.ofHours(1));
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer("tomato-live").subject(UUID.randomUUID().toString()).claim("role", "CUSTOMER")
                .expirationTime(Date.from(Instant.now().minusSeconds(5))).build();
        SignedJWT token = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        token.sign(new MACSigner(key));
        assertThatThrownBy(() -> service.decode(token.serialize())).isInstanceOf(BadJwtException.class);
    }
}
