package com.ems.common.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * A broker outage costs at most one connection attempt per outbox pass, however many rows are
 * waiting, and each row's attempts stay bounded by its backoff and {@code max-attempts}
 * (docs/resilience.md). Uses a real {@link RabbitTemplate} pointed at a port nothing serves,
 * or at a socket that accepts and never speaks AMQP.
 */
class OutboxBrokerOutageTest {

    private final List<AutoCloseable> closeables = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        for (AutoCloseable c : closeables) c.close();
    }

    @Test
    void refusedBrokerCostsOneAttemptPerPassAndLeavesTheRestUntouched() throws Exception {
        int port;
        try (var s = new ServerSocket(0)) {
            port = s.getLocalPort(); // closed again: connections are refused
        }
        var outcome = runPasses(port, 3, Duration.ofSeconds(2));

        assertThat(outcome.failedPublishes).as("one attempt per pass").isEqualTo(3);
        // The head row of each pass failed and backed off; nothing else was attempted.
        assertThat(outcome.events.stream().mapToInt(OutboxEvent::getAttempts).sum())
                .isEqualTo(3);
        assertThat(outcome.events.stream().filter(e -> e.getAttempts() == 0)).hasSize(97);
    }

    @Test
    void silentBrokerIsBoundedByTheConnectionTimeout() throws Exception {
        // Accepts TCP and never answers the AMQP handshake: the case where a default client
        // would wait for each row in turn.
        var silent = new ServerSocket(0);
        closeables.add(silent);
        var held = new CopyOnWriteArrayList<Socket>();
        Thread.ofVirtual().start(() -> {
            try {
                while (true) held.add(silent.accept());
            } catch (java.io.IOException ignored) {
                // closed by the test
            }
        });
        closeables.add(() -> {
            for (Socket s : held) s.close();
        });

        long start = System.nanoTime();
        var outcome = runPasses(silent.getLocalPort(), 1, Duration.ofSeconds(1));
        long millis = (System.nanoTime() - start) / 1_000_000;

        assertThat(outcome.failedPublishes).isEqualTo(1);
        assertThat(outcome.events.stream().mapToInt(OutboxEvent::getAttempts).sum())
                .isEqualTo(1);
        // One handshake wait, not 100 of them.
        assertThat(millis).as("pass bounded by one connection attempt").isLessThan(12_000);
        assertThat(held).as("one connection opened for the whole pass").hasSizeLessThanOrEqualTo(2);
    }

    @Test
    void brokerBehindAProxyThatResetsCostsOneAttemptPerPass() throws Exception {
        // What a stopped broker looks like behind Docker's port mapping or a load balancer:
        // the connection is accepted and then dropped before the handshake.
        var proxy = new ServerSocket(0);
        closeables.add(proxy);
        Thread.ofVirtual().start(() -> {
            try {
                while (true) {
                    Socket s = proxy.accept();
                    s.setSoLinger(true, 0); // close with a reset
                    s.close();
                }
            } catch (java.io.IOException ignored) {
                // closed by the test
            }
        });

        var outcome = runPasses(proxy.getLocalPort(), 3, Duration.ofSeconds(2));

        assertThat(outcome.failedPublishes).as("one attempt per pass").isEqualTo(3);
        assertThat(outcome.events.stream().filter(e -> e.getAttempts() == 0)).hasSize(97);
    }

    @Test
    void backoffWithJitterNeverExceedsTheCeilingAndSpreadsRows() {
        var props = new OutboxProperties();
        Instant now = Instant.parse("2026-12-26T00:00:00Z");
        var waits = new java.util.HashSet<Long>();
        for (int i = 0; i < 200; i++) {
            long wait = Duration.between(now, props.nextAttemptAfter(20, now)).toMillis();
            assertThat(wait).isBetween(240_000L, 300_000L); // 5 min ceiling, at most 20% off
            waits.add(wait);
        }
        assertThat(waits.size())
                .as("rows that failed together do not all come due together")
                .isGreaterThan(50);
        long first = Duration.between(now, props.nextAttemptAfter(1, now)).toMillis();
        assertThat(first).isBetween(1_600L, 2_000L);
    }

    private record Outcome(List<OutboxEvent> events, double failedPublishes) {}

    private Outcome runPasses(int port, int passes, Duration connectionTimeout) {
        var connections = new CachingConnectionFactory("127.0.0.1", port);
        connections.setConnectionTimeout((int) connectionTimeout.toMillis());
        closeables.add(connections::destroy);
        var template = new RabbitTemplate(connections);
        // As RabbitTopologyConfig: envelopes travel as JSON.
        template.setMessageConverter(new org.springframework.amqp.support.converter.JacksonJsonMessageConverter(
                JsonMapper.builder().build()));

        List<OutboxEvent> events = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            events.add(new OutboxEvent(
                    UUID.randomUUID(),
                    "Test",
                    "agg-" + i,
                    "test.event",
                    "{\"n\":" + i + "}",
                    null,
                    null,
                    Instant.now()));
        }
        var repository = mock(OutboxRepository.class);
        var claims = new AtomicInteger();
        // Every pass claims all rows that are still unsent and have not failed yet, in order,
        // as claimDue would right after the previous pass (backoff is minutes away).
        when(repository.claimDue(anyInt(), anyInt())).thenAnswer(inv -> {
            claims.incrementAndGet();
            return events.stream().filter(e -> e.getAttempts() == 0).toList();
        });
        var meters = new SimpleMeterRegistry();
        var poller = new OutboxPoller(
                repository,
                template,
                JsonMapper.builder().build(),
                new OutboxProperties(),
                com.ems.common.observability.TraceContextCarrier.NOOP,
                meters);
        for (int i = 0; i < passes; i++) poller.publishPending();
        assertThat(claims.get()).isEqualTo(passes);
        var failed = meters.find("ems.outbox.publish").tag("result", "failed").counter();
        return new Outcome(events, failed == null ? 0 : failed.count());
    }
}
