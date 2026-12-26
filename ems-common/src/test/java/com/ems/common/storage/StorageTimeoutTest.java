package com.ems.common.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * A slow object store costs a caller no more than {@code ems.storage.http.call-timeout}, and
 * only {@code max-connections} callers reach it at once (docs/resilience.md). The store is a
 * local stub that holds every request for 5s; the client is the one {@link
 * StorageAutoConfiguration} builds.
 */
class StorageTimeoutTest {

    static final Duration CALL_BUDGET = Duration.ofMillis(1_500);

    HttpServer slowStore;
    final AtomicInteger inFlight = new AtomicInteger();
    final AtomicInteger maxInFlight = new AtomicInteger();
    final AtomicInteger requests = new AtomicInteger();
    S3Client client;

    @BeforeEach
    void start() throws Exception {
        slowStore = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slowStore.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        slowStore.createContext("/", ex -> {
            requests.incrementAndGet();
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                Thread.sleep(5_000);
                ex.sendResponseHeaders(200, -1);
            } catch (Exception ignored) {
                // client gave up
            } finally {
                inFlight.decrementAndGet();
                ex.close();
            }
        });
        slowStore.start();

        var http = new StorageProperties.Http(
                Duration.ofMillis(500), // connect
                Duration.ofMillis(600), // read
                Duration.ofMillis(200), // pool wait
                3, // connections
                Duration.ofMillis(700), // one attempt
                CALL_BUDGET, // whole call
                1); // retries
        var properties = new StorageProperties(
                "http://127.0.0.1:" + slowStore.getAddress().getPort(),
                null,
                "us-east-1",
                "test-access",
                "test-secret",
                true,
                List.of(),
                http);
        var config = new StorageAutoConfiguration();
        client = config.storageClient(properties, config.storageCredentials(properties));
    }

    @AfterEach
    void stop() {
        client.close();
        slowStore.stop(0);
    }

    @Test
    void oneCallGivesUpWithinItsBudget() {
        long start = System.nanoTime();
        assertThatThrownBy(
                        () -> client.headObject(r -> r.bucket("ems-documents").key("k")))
                .isInstanceOf(SdkClientException.class);
        long millis = (System.nanoTime() - start) / 1_000_000;
        assertThat(millis).isLessThan(CALL_BUDGET.toMillis() + 300);
        // Retried once (two attempts), both inside the budget.
        assertThat(requests.get()).isBetween(1, 2);
    }

    @Test
    void manyCallersAreReleasedInTimeAndOnlyAFewReachTheStore() throws Exception {
        int callers = 30;
        // Platform threads, as Tomcat's request threads are.
        var threads = Executors.newFixedThreadPool(callers);
        List<Future<Long>> results = new ArrayList<>();
        long start = System.nanoTime();
        for (int i = 0; i < callers; i++) {
            results.add(threads.submit(() -> {
                long t = System.nanoTime();
                try {
                    client.headObject(r -> r.bucket("ems-documents").key("k"));
                } catch (SdkClientException expected) {
                    // timed out, or no pooled connection in time
                }
                return (System.nanoTime() - t) / 1_000_000;
            }));
        }
        for (var f : results) {
            assertThat(f.get()).as("each caller freed within the budget").isLessThan(CALL_BUDGET.toMillis() + 300);
        }
        long total = (System.nanoTime() - start) / 1_000_000;
        threads.shutdown();

        assertThat(total).isLessThan(CALL_BUDGET.toMillis() + 500);
        // 3 pooled connections, attempts of 700ms inside a 1.5s budget: at most 3 x 3 requests
        // reach the store. Unpooled, 30 callers with one retry each would send 60. (The stub
        // keeps an abandoned request "in flight" for its whole 5s sleep, so its in-flight peak
        // counts given-up attempts too and is not the client's concurrency.)
        assertThat(requests.get())
                .as("the connection pool caps calls reaching the store")
                .isLessThanOrEqualTo(9);
    }
}
