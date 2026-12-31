package com.ems.common.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.ems.common.messaging.QueueFactory;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Rows that backed off only because the broker was unreachable are published as soon as it
 * is back, not when their backoff runs out; rows that failed for another reason keep theirs;
 * and two pollers still never publish a row twice. Real PostgreSQL and RabbitMQ: the broker
 * outage is {@code rabbitmqctl stop_app}, which refuses connections and keeps durable queues,
 * as in the load test's disruption run (docs/performance.md).
 *
 * <p>The backoff is a minute without jitter, so a row published within a pass or two of the
 * broker's return was released, not merely due.
 */
@SpringBootTest(
        classes = OutboxRecoveryIntegrationTest.TestApp.class,
        properties = {
            "spring.flyway.enabled=false",
            "spring.jpa.hibernate.ddl-auto=none",
            "spring.sql.init.mode=always",
            "spring.sql.init.schema-locations=classpath:db/common/outbox.sql,classpath:db/common/outbox-trace-context.sql",
            // Passes are driven by the test; the scheduler only runs its first one at startup.
            "ems.outbox.poll-interval=1h",
            "ems.outbox.backoff-initial=60s",
            "ems.outbox.backoff-jitter=0",
        })
@Testcontainers
class OutboxRecoveryIntegrationTest {

    private static final String SERVICE = "outboxtest";
    private static final String QUEUE = QueueFactory.workQueue(SERVICE);
    private static final String TYPE = "outboxtest.event.created";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Container
    @ServiceConnection
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:4-management");

    /** A fresh poller per test, so what one test leaves in its memory cannot reach the next. */
    private OutboxPoller poller;

    @Autowired
    private OutboxRepository repository;

    @Autowired
    private OutboxProperties properties;

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TransactionTemplate tx;

    private final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach
    void newPoller() {
        poller = new OutboxPoller(repository, rabbitTemplate, json, properties);
    }

    @AfterEach
    void cleanUp() throws Exception {
        brokerUp();
        jdbc.update("DELETE FROM outbox_event");
        while (rabbitTemplate.receive(QUEUE) != null) {
            // purge
        }
    }

    @Test
    void aLoneRowIsPublishedAsSoonAsTheBrokerIsBack() throws Exception {
        UUID id = insert(1).getFirst();
        brokerDown();

        pass(poller);
        assertThat(attempts(id)).isEqualTo(1);
        Instant backedOffUntil = nextAttemptAt(id);
        assertThat(backedOffUntil).isAfter(Instant.now().plusSeconds(50));

        // Still down: nothing is due, the connection check fails, and the row keeps both its
        // attempts and its backoff.
        pass(poller);
        pass(poller);
        assertThat(attempts(id)).isEqualTo(1);
        assertThat(nextAttemptAt(id)).isEqualTo(backedOffUntil);
        assertThat(poller.rememberedForOutage()).isEqualTo(1);

        brokerUp();
        pass(poller); // the connection opens: the row is due again
        pass(poller); // and published, a minute early

        assertThat(sentAt(id)).isNotNull();
        assertThat(attempts(id)).isEqualTo(2);
        assertThat(received()).containsExactly(id);
        assertThat(poller.rememberedForOutage()).isZero();
    }

    @Test
    void rowsBackedOffDuringAnOutageFollowTheFirstPublishAndOtherFailuresKeepTheirBackoff() throws Exception {
        List<UUID> ids = insert(5);
        // A row that failed earlier for a reason of its own; the poller did not see it fail
        // for want of a connection, so the broker's return says nothing about it.
        UUID other = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO outbox_event (id, aggregate_type, aggregate_id, type, payload, created_at, attempts, next_attempt_at)"
                        + " VALUES (?, 'Test', 'other', ?, '{}'::jsonb, now(), 1, ?)",
                other,
                TYPE,
                Timestamp.from(Instant.now().plusSeconds(600)));
        Instant otherDue = nextAttemptAt(other);

        brokerDown();
        for (int i = 0; i < 3; i++) pass(poller); // one row backs off per pass
        assertThat(ids.stream().filter(id -> attempts(id) == 1 && sentAt(id) == null))
                .hasSize(3);
        assertThat(ids.stream().filter(id -> attempts(id) == 0)).hasSize(2);

        brokerUp();
        pass(poller); // publishes the two untried rows, then releases the three
        pass(poller); // publishes those

        assertThat(ids).allSatisfy(id -> assertThat(sentAt(id)).isNotNull());
        assertThat(received()).containsExactlyInAnyOrderElementsOf(ids);
        assertThat(sentAt(other)).isNull();
        assertThat(attempts(other)).isEqualTo(1);
        assertThat(nextAttemptAt(other)).isEqualTo(otherDue);
    }

    @Test
    void twoPollersPublishEveryRowExactlyOnceAcrossAnOutage() throws Exception {
        var second = new OutboxPoller(repository, rabbitTemplate, json, properties);
        List<UUID> ids = insert(250);

        brokerDown();
        for (int i = 0; i < 2; i++) {
            pass(poller);
            pass(second);
        }
        assertThat(ids.stream().filter(id -> attempts(id) == 1 && sentAt(id) == null))
                .hasSize(4);

        brokerUp();
        var a = CompletableFuture.runAsync(() -> drainWith(poller));
        var b = CompletableFuture.runAsync(() -> drainWith(second));
        CompletableFuture.allOf(a, b).get();

        List<UUID> got = received();
        assertThat(got).hasSize(ids.size()).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(ids);
        assertThat(poller.rememberedForOutage()).isZero();
        assertThat(second.rememberedForOutage()).isZero();
    }

    /** Passes until nothing is left; well inside the minute the backoff would have cost. */
    private void drainWith(OutboxPoller p) {
        for (int i = 0; i < 10 && unsent() > 0; i++) pass(p);
    }

    private void pass(OutboxPoller p) {
        tx.executeWithoutResult(status -> p.publishPending());
    }

    private List<UUID> insert(int n) {
        List<UUID> ids = new ArrayList<>();
        Instant base = Instant.now().minusSeconds(1);
        for (int i = 0; i < n; i++) {
            UUID id = UUID.randomUUID();
            jdbc.update(
                    "INSERT INTO outbox_event (id, aggregate_type, aggregate_id, type, payload, created_at)"
                            + " VALUES (?, 'Test', ?, ?, ?::jsonb, ?)",
                    id,
                    "agg-" + i,
                    TYPE,
                    "{\"n\":" + i + "}",
                    Timestamp.from(base.plusMillis(i)));
            ids.add(id);
        }
        return ids;
    }

    private List<UUID> received() {
        List<UUID> ids = new ArrayList<>();
        Message m;
        while ((m = rabbitTemplate.receive(QUEUE, 2_000)) != null) {
            ids.add(UUID.fromString(json.readTree(m.getBody()).get("eventId").asString()));
        }
        return ids;
    }

    private int attempts(UUID id) {
        return jdbc.queryForObject("SELECT attempts FROM outbox_event WHERE id = ?", Integer.class, id);
    }

    private Instant nextAttemptAt(UUID id) {
        return jdbc.queryForObject("SELECT next_attempt_at FROM outbox_event WHERE id = ?", Timestamp.class, id)
                .toInstant();
    }

    private Timestamp sentAt(UUID id) {
        return jdbc.queryForObject("SELECT sent_at FROM outbox_event WHERE id = ?", Timestamp.class, id);
    }

    private int unsent() {
        return jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE sent_at IS NULL", Integer.class);
    }

    /**
     * Stops the broker's application and waits until this client has noticed: stop_app closes
     * connections asynchronously, and until the close arrives the cached connection still
     * looks open, as it would for any client in the first moments of a real outage.
     */
    private void brokerDown() throws Exception {
        assertThat(RABBIT.execInContainer("rabbitmqctl", "stop_app").getExitCode())
                .isZero();
        Awaitility.await().atMost(Duration.ofSeconds(15)).until(() -> {
            try {
                rabbitTemplate.execute(channel -> channel.isOpen());
                return false;
            } catch (RuntimeException expected) {
                return true;
            }
        });
    }

    private static void brokerUp() throws Exception {
        assertThat(RABBIT.execInContainer("rabbitmqctl", "start_app").getExitCode())
                .isZero();
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApp {

        @Bean
        Declarables outboxTestTopology() {
            return QueueFactory.declare(SERVICE, List.of("outboxtest.event.*"));
        }
    }
}
