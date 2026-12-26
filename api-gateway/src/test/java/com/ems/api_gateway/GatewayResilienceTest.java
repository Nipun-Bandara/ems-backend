package com.ems.api_gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Bounded calls at the gateway (docs/resilience.md): the key set fetch and the proxied call to
 * a service each have a deadline, and neither failure ever lets a request through.
 *
 * <p>Stubs: a JWK Set endpoint whose behaviour the test switches, a downstream service that
 * answers slowly ({@code /api/leaves/**}) and one that answers at once ({@code
 * /api/timesheets/**}), and a route whose service is not listening ({@code /api/claims/**}).
 * Redis points at a closed port, so the rate limiter fails open quickly.
 *
 * <p>Ordered: the key set is cached once fetched, so the "key set unavailable" case runs
 * before the first successful fetch.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.config.import=",
            "ALLOWED_ORIGINS=http://localhost:3000",
            "spring.http.clients.connect-timeout=500ms",
            "spring.http.clients.read-timeout=1s",
            "app.security.jwt.refresh-min-interval=1s",
            "management.server.port=0"
        })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class GatewayResilienceTest {

    static final RSAKey KEY = rsa("gateway-test");
    static final RSAKey OTHER_KEY = rsa("gateway-test"); // same kid, different key

    /** ok | slow | error */
    static final AtomicReference<String> JWKS_MODE = new AtomicReference<>("slow");

    static final AtomicInteger UPSTREAM_CALLS = new AtomicInteger();
    static final HttpServer STUBS = stubs();
    static final int CLOSED_PORT = closedPort();

    @LocalServerPort
    int port;

    final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry p) {
        String stub = "http://127.0.0.1:" + STUBS.getAddress().getPort();
        p.add("app.security.jwt.jwks-uri", () -> stub + "/.well-known/jwks.json");
        p.add("IDENTITY_SERVICE_URL", () -> stub);
        p.add("ORG_SERVICE_URL", () -> stub);
        p.add("EMPLOYEE_SERVICE_URL", () -> stub);
        p.add("LEAVE_SERVICE_URL", () -> stub);
        p.add("TIMESHEET_SERVICE_URL", () -> stub);
        p.add("CLAIM_SERVICE_URL", () -> "http://127.0.0.1:" + CLOSED_PORT);
        p.add("REDIS_HOST", () -> "127.0.0.1");
        p.add("REDIS_PORT", () -> String.valueOf(CLOSED_PORT));
    }

    @AfterAll
    static void stop() {
        STUBS.stop(0);
    }

    @Test
    @Order(1)
    void keySetThatCannotBeFetchedInTimeFailsClosedWith503() throws Exception {
        JWKS_MODE.set("slow"); // answers after 2s; the fetch gives up after 500ms
        int before = UPSTREAM_CALLS.get();

        long start = System.nanoTime();
        var response = get("/api/timesheets/me", token(KEY));
        long millis = (System.nanoTime() - start) / 1_000_000;

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).contains("\"code\":\"auth_unavailable\"");
        assertThat(response.headers().firstValue("Retry-After")).hasValue("5");
        assertThat(millis).as("bounded by the JWKS timeouts").isLessThan(1_500);
        assertThat(UPSTREAM_CALLS.get()).as("never forwarded").isEqualTo(before);

        JWKS_MODE.set("error");
        assertThat(get("/api/timesheets/me", token(KEY)).statusCode()).isEqualTo(503);
        assertThat(UPSTREAM_CALLS.get()).isEqualTo(before);
    }

    @Test
    @Order(2)
    void badTokensStayUnauthorizedOnceKeysAreAvailable() throws Exception {
        // Within the refetch interval after the failures the keys are still unavailable:
        // a valid token gets 503 (retry), never 401 (signed out) and never through.
        JWKS_MODE.set("ok");
        assertThat(get("/api/timesheets/me", token(KEY)).statusCode()).isEqualTo(503);
        Thread.sleep(1_200);
        assertThat(get("/api/timesheets/me", token(KEY)).statusCode()).isEqualTo(200);

        int before = UPSTREAM_CALLS.get();
        var forged = get("/api/timesheets/me", token(OTHER_KEY));
        assertThat(forged.statusCode()).isEqualTo(401);
        assertThat(forged.body()).doesNotContain("auth_unavailable");

        // Unknown key id: triggers one refetch, then rate limited refetches. Both stay 401.
        RSAKey stranger = rsa("unknown-kid");
        assertThat(get("/api/timesheets/me", token(stranger)).statusCode()).isEqualTo(401);
        assertThat(get("/api/timesheets/me", token(stranger)).statusCode()).isEqualTo(401);

        // Key set unavailable again: cached keys keep working, a bad token is still refused.
        JWKS_MODE.set("error");
        assertThat(get("/api/timesheets/me", token(KEY)).statusCode()).isEqualTo(200);
        assertThat(get("/api/timesheets/me", token(OTHER_KEY)).statusCode()).isEqualTo(401);
        assertThat(get("/api/timesheets/me", "not-a-jwt").statusCode()).isEqualTo(401);
        assertThat(UPSTREAM_CALLS.get())
                .as("only the two valid tokens reached a service")
                .isEqualTo(before + 1);
        JWKS_MODE.set("ok");
    }

    @Test
    @Order(3)
    void slowServiceTimesOutWithin504BudgetAndDoesNotStarveOtherRoutes() throws Exception {
        JWKS_MODE.set("ok");
        String token = token(KEY);

        int parallel = 40;
        long start = System.nanoTime();
        List<CompletableFuture<HttpResponse<String>>> slow = new ArrayList<>();
        for (int i = 0; i < parallel; i++) {
            slow.add(http.sendAsync(request("/api/leaves/slow", token), HttpResponse.BodyHandlers.ofString()));
        }
        // While all of those wait on the slow service, another route answers at once.
        Thread.sleep(200);
        long fastStart = System.nanoTime();
        var fast = get("/api/timesheets/me", token);
        long fastMillis = (System.nanoTime() - fastStart) / 1_000_000;
        assertThat(fast.statusCode()).isEqualTo(200);
        assertThat(fastMillis).as("other routes unaffected").isLessThan(500);

        for (var f : slow) {
            var r = f.get();
            assertThat(r.statusCode()).isEqualTo(504);
            assertThat(r.body()).contains("\"code\":\"upstream_timeout\"");
        }
        long allMillis = (System.nanoTime() - start) / 1_000_000;
        assertThat(allMillis)
                .as("every slow call released at the 1s read timeout")
                .isLessThan(2_500);
    }

    @Test
    @Order(4)
    void unreachableServiceIs502() throws Exception {
        JWKS_MODE.set("ok");
        var r = get("/api/claims/mine", token(KEY));
        assertThat(r.statusCode()).isEqualTo(502);
        assertThat(r.body()).contains("\"code\":\"upstream_unavailable\"");
    }

    // --- helpers

    HttpRequest request(String path, String token) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token)
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();
    }

    HttpResponse<String> get(String path, String token) throws Exception {
        return http.send(request(path, token), HttpResponse.BodyHandlers.ofString());
    }

    static String token(RSAKey key) {
        try {
            var jwt = new SignedJWT(
                    new JWSHeader.Builder(JWSAlgorithm.RS256)
                            .keyID(key.getKeyID())
                            .type(JOSEObjectType.JWT)
                            .build(),
                    new JWTClaimsSet.Builder()
                            .subject("resilience@example.test")
                            .claim("userId", 4242)
                            .claim("roles", List.of("EMPLOYEE"))
                            .expirationTime(new Date(System.currentTimeMillis() + 600_000))
                            .build());
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static RSAKey rsa(String kid) {
        try {
            return new RSAKeyGenerator(2048).keyID(kid).generate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static int closedPort() {
        try (var s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static HttpServer stubs() {
        try {
            HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            s.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            s.createContext("/.well-known/jwks.json", ex -> {
                String mode = JWKS_MODE.get();
                if (mode.equals("slow")) sleep(2_000);
                byte[] body = mode.equals("error")
                        ? "{}".getBytes(StandardCharsets.UTF_8)
                        : new JWKSet(KEY.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
                respond(ex, mode.equals("error") ? 500 : 200, body);
            });
            s.createContext("/api/leaves/slow", ex -> {
                UPSTREAM_CALLS.incrementAndGet();
                sleep(3_000);
                respond(ex, 200, "{}".getBytes(StandardCharsets.UTF_8));
            });
            s.createContext("/api/timesheets/me", ex -> {
                UPSTREAM_CALLS.incrementAndGet();
                respond(ex, 200, "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            });
            s.start();
            return s;
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static void respond(com.sun.net.httpserver.HttpExchange ex, int status, byte[] body) {
        try {
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, body.length);
            ex.getResponseBody().write(body);
        } catch (java.io.IOException ignored) {
            // the caller gave up (timeout cases)
        } finally {
            ex.close();
        }
    }

    static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
