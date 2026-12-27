package com.ems.identity_service.security;

import io.jsonwebtoken.JwsHeader;
import io.jsonwebtoken.LocatorAdapter;
import io.jsonwebtoken.security.InvalidKeyException;
import io.jsonwebtoken.security.Jwk;
import io.jsonwebtoken.security.JwkSet;
import io.jsonwebtoken.security.Jwks;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Key;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Picks the key a token is verified with, by its {@code kid}.
 *
 * <p>Tokens are always signed with the current key ({@link RsaKeyProvider}), and a token naming
 * it is verified with it. A token naming another key is verified only if that key is in the
 * published key set: the {@code jwks.json} the gateway verifies access tokens against
 * ({@code app.security.jwt.verification-keys-path}, ConfigMap {@code identity-jwks}). During a
 * signing-key rotation that set still lists the previous key, so refresh tokens signed with it
 * keep working until the key is retired from the set, exactly as access tokens do at the gateway
 * (docs/secrets.md#rotating-the-signing-key). Retiring a key there stops both.
 *
 * <p>The file is re-read at most every {@link #RELOAD_INTERVAL}, and only for a {@code kid} that is
 * not the current key, so the common case never touches the disk. With no path configured, or no
 * file at it, only the current key verifies, as before.
 */
@Component
public class VerificationKeyLocator extends LocatorAdapter<Key> {

    private static final Logger log = LoggerFactory.getLogger(VerificationKeyLocator.class);

    /** Matches the gateway's refetch floor: a retired key stops working within about this long. */
    static final Duration RELOAD_INTERVAL = Duration.ofSeconds(30);

    private final RsaKeyProvider current;
    private final Path publishedKeySet;
    private final Clock clock;

    private Map<String, RSAPublicKey> published = Map.of();
    private Instant loadedAt = Instant.MIN;

    @Autowired
    public VerificationKeyLocator(
            RsaKeyProvider current, @Value("${app.security.jwt.verification-keys-path:}") String publishedKeySet) {
        this(current, publishedKeySet, Clock.systemUTC());
    }

    VerificationKeyLocator(RsaKeyProvider current, String publishedKeySet, Clock clock) {
        this.current = current;
        this.publishedKeySet = StringUtils.hasText(publishedKeySet) ? Path.of(publishedKeySet) : null;
        this.clock = clock;
    }

    @Override
    protected Key locate(JwsHeader header) {
        String kid = header.getKeyId();
        // No kid: a token minted before kids were written. Only the current key could have signed it.
        if (kid == null || kid.equals(current.getKeyId())) {
            return current.getPublicKey();
        }
        RSAPublicKey key = publishedKeys().get(kid);
        if (key == null) {
            throw new InvalidKeyException("No published verification key for kid " + kid);
        }
        return key;
    }

    private synchronized Map<String, RSAPublicKey> publishedKeys() {
        Instant now = clock.instant();
        if (publishedKeySet == null || now.isBefore(loadedAt.plus(RELOAD_INTERVAL))) {
            return published;
        }
        loadedAt = now;
        if (!Files.isRegularFile(publishedKeySet)) {
            published = Map.of();
            return published;
        }
        try {
            JwkSet set = Jwks.setParser().build().parse(Files.readString(publishedKeySet, StandardCharsets.UTF_8));
            Map<String, RSAPublicKey> keys = new HashMap<>();
            for (Jwk<?> jwk : set.getKeys()) {
                if (jwk.getId() != null && jwk.toKey() instanceof RSAPublicKey rsa) {
                    keys.put(jwk.getId(), rsa);
                }
            }
            published = Map.copyOf(keys);
        } catch (IOException | RuntimeException e) {
            // Keep what was loaded before: a half-written or broken file must not retire every
            // previous key at once. The current key is unaffected either way.
            log.warn(
                    "Could not read the published key set at {}; keeping {} previously loaded key(s)",
                    publishedKeySet,
                    published.size(),
                    e);
        }
        return published;
    }
}
