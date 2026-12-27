package com.ems.identity_service.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ems.identity_service.entity.UserEntity;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Real keys and real tokens through a signing-key rotation: identity has switched from key A to
 * key B, and the published key set decides whether a refresh token signed with A still verifies.
 */
class VerificationKeyLocatorTest {

    @TempDir
    Path dir;

    private RsaKeyProvider keyA;
    private RsaKeyProvider keyB;
    private Path keySet;
    private MutableClock clock;

    @BeforeEach
    void setUp() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("development");
        keyA = new RsaKeyProvider("", "", environment);
        keyB = new RsaKeyProvider("", "", environment);
        keySet = dir.resolve("jwks.json");
        clock = new MutableClock();
    }

    @Test
    void aTokenSignedWithThePreviousKeyVerifiesWhileThatKeyIsPublished() throws IOException {
        publish(keyA, keyB);
        String refresh = service(keyA, "").generateRefreshToken(user(), "jti-1", "family-1");

        assertThat(service(keyB, keySet.toString()).extractJti(refresh)).isEqualTo("jti-1");
    }

    @Test
    void retiringThePreviousKeyRefusesItsTokensAfterTheReloadInterval() throws IOException {
        publish(keyA, keyB);
        String refresh = service(keyA, "").generateRefreshToken(user(), "jti-1", "family-1");
        JwtService rotated = service(keyB, keySet.toString());
        assertThat(rotated.extractJti(refresh)).isEqualTo("jti-1");

        publish(keyB);
        clock.advance(VerificationKeyLocator.RELOAD_INTERVAL.plusSeconds(1));

        assertThatThrownBy(() -> rotated.extractJti(refresh)).isInstanceOf(JwtException.class);
    }

    @Test
    void aKeyThatWasNeverPublishedIsRefused() throws IOException {
        publish(keyB);
        String refresh = service(keyA, "").generateRefreshToken(user(), "jti-1", "family-1");

        assertThatThrownBy(() -> service(keyB, keySet.toString()).extractJti(refresh))
                .isInstanceOf(JwtException.class);
    }

    @Test
    void withoutAPublishedKeySetOnlyTheCurrentKeyVerifies() {
        String previous = service(keyA, "").generateRefreshToken(user(), "jti-1", "family-1");
        JwtService rotated = service(keyB, "");
        String fresh = rotated.generateRefreshToken(user(), "jti-2", "family-1");

        assertThat(rotated.extractJti(fresh)).isEqualTo("jti-2");
        assertThatThrownBy(() -> rotated.extractJti(previous)).isInstanceOf(JwtException.class);
        assertThatThrownBy(() ->
                        service(keyB, dir.resolve("absent.json").toString()).extractJti(previous))
                .isInstanceOf(JwtException.class);
    }

    /** Naming a published kid is not enough: the signature must be that key's. */
    @Test
    void aTokenClaimingAPublishedKidButSignedWithAnotherKeyIsRefused() throws Exception {
        publish(keyA, keyB);
        var attacker = KeyPairGenerator.getInstance("RSA");
        attacker.initialize(2048);
        String forged = Jwts.builder()
                .header()
                .keyId(keyA.getKeyId())
                .and()
                .subject("ada")
                .id("jti-1")
                .claim(JwtService.FAMILY_ID_CLAIM, "family-1")
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(attacker.generateKeyPair().getPrivate(), Jwts.SIG.RS256)
                .compact();

        assertThatThrownBy(() -> service(keyB, keySet.toString()).extractJti(forged))
                .isInstanceOf(JwtException.class);
    }

    /** A half-written file must not retire every previous key at once. */
    @Test
    void anUnreadableKeySetKeepsTheKeysLoadedBefore() throws IOException {
        publish(keyA, keyB);
        String refresh = service(keyA, "").generateRefreshToken(user(), "jti-1", "family-1");
        JwtService rotated = service(keyB, keySet.toString());
        assertThat(rotated.extractJti(refresh)).isEqualTo("jti-1");

        Files.writeString(keySet, "{\"keys\": [");
        clock.advance(VerificationKeyLocator.RELOAD_INTERVAL.plusSeconds(1));

        assertThat(rotated.extractJti(refresh)).isEqualTo("jti-1");
    }

    private JwtService service(RsaKeyProvider signer, String keySetPath) {
        JwtService service = new JwtService(signer, new VerificationKeyLocator(signer, keySetPath, clock));
        ReflectionTestUtils.setField(
                service, "jwtExpiration", Duration.ofMinutes(15).toMillis());
        ReflectionTestUtils.setField(
                service, "refreshExpiration", Duration.ofDays(7).toMillis());
        return service;
    }

    /** Writes the key set the way deploy/secrets/seal.py does: kid, kty, use, alg, n, e. */
    private void publish(RsaKeyProvider... keys) throws IOException {
        String body = Stream.of(keys)
                .map(k -> "{\"kty\":\"RSA\",\"use\":\"sig\",\"alg\":\"RS256\",\"kid\":\"%s\",\"n\":\"%s\",\"e\":\"%s\"}"
                        .formatted(
                                k.getKeyId(),
                                b64(k.getPublicKey().getModulus()),
                                b64(k.getPublicKey().getPublicExponent())))
                .collect(Collectors.joining(","));
        Files.writeString(keySet, "{\"keys\":[" + body + "]}");
    }

    private static String b64(BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) {
            bytes = Arrays.copyOfRange(bytes, 1, bytes.length);
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static UserEntity user() {
        return UserEntity.builder()
                .userId(7L)
                .username("ada")
                .email("ada@ems.local")
                .build();
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-27T00:00:00Z");

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
