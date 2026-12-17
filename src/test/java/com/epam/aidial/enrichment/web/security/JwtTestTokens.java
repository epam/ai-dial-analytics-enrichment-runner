package com.epam.aidial.enrichment.web.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.Map;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

/**
 * Mints locally-signed (HMAC HS256) JWTs for security slice tests, so they need no live JWKS endpoint.
 * The same shared secret backs {@link TestSecurityConfig}'s decoder, so tokens minted here verify.
 * Signs with Nimbus JOSE+JWT, the library Spring Security's resource server already uses to decode them.
 */
public final class JwtTestTokens {

    /** At least 256 bits, as required for HS256. */
    static final String SECRET = "test-secret-key-for-runner-auth-tests-0123456789";

    /** The issuer the auth tests configure as an identity provider. */
    public static final String ISSUER = "https://test-issuer.example";

    /** The audience the auth tests configure as accepted. */
    public static final String AUDIENCE = "enrichment-runner";

    private JwtTestTokens() {
    }

    public static SecretKey hmacSecretKey() {
        return new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    /** A valid token for the configured issuer and audience, carrying the given provider roles. */
    public static String tokenWithRoles(String... roles) {
        return token(ISSUER, AUDIENCE, Map.of("oid", "test-principal", "roles", List.of(roles)));
    }

    public static String token(String issuer, String audience, Map<String, Object> claims) {
        long now = System.currentTimeMillis();
        return sign(issuer, audience, claims, now, now + 900_000);
    }

    public static String expiredToken(String issuer, String audience, Map<String, Object> claims) {
        long past = System.currentTimeMillis() - 3_600_000;
        return sign(issuer, audience, claims, past, past + 60_000);
    }

    private static String sign(String issuer, String audience, Map<String, Object> claims, long issuedAt, long expiresAt) {
        JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .audience(List.of(audience))
                .issueTime(new Date(issuedAt))
                .expirationTime(new Date(expiresAt));
        claims.forEach(builder::claim);
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), builder.build());
        try {
            jwt.sign(new MACSigner(hmacSecretKey()));
        } catch (JOSEException e) {
            throw new IllegalStateException("Cannot sign test JWT", e);
        }
        return jwt.serialize();
    }
}
