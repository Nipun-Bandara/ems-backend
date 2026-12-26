package com.ems.notification_service.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mail.MailException;
import org.springframework.mail.MailParseException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;

/** The SMTP guard: bounded sends, a breaker that opens and recovers, bounded concurrency. */
class GuardedMailSenderTest {

    static MailResilienceProperties props(Duration openWait, int maxConcurrent, Duration maxWait) {
        return new MailResilienceProperties(50, 10, 5, openWait, 2, maxConcurrent, maxWait);
    }

    static SimpleMailMessage message() {
        var m = new SimpleMailMessage();
        m.setFrom("no-reply@example.test");
        m.setTo("someone@example.test");
        m.setSubject("s");
        m.setText("t");
        return m;
    }

    @Test
    void silentRelayTimesOutThenTheBreakerStopsCallingIt() throws Exception {
        // Accepts TCP and never sends the SMTP greeting.
        try (var relay = new ServerSocket(0)) {
            List<Socket> accepted = new CopyOnWriteArrayList<>();
            Thread.ofVirtual().start(() -> {
                try {
                    while (true) accepted.add(relay.accept());
                } catch (java.io.IOException ignored) {
                    // closed
                }
            });
            var smtp = new JavaMailSenderImpl();
            smtp.setHost("127.0.0.1");
            smtp.setPort(relay.getLocalPort());
            var javaMail = new Properties();
            javaMail.put("mail.smtp.connectiontimeout", "300");
            javaMail.put("mail.smtp.timeout", "300");
            javaMail.put("mail.smtp.writetimeout", "300");
            smtp.setJavaMailProperties(javaMail);

            var meters = new SimpleMeterRegistry();
            var guard = new GuardedMailSender(
                    smtp, props(Duration.ofMinutes(1), 4, Duration.ofMillis(100)), provider(meters));

            for (int i = 0; i < 5; i++) {
                long start = System.nanoTime();
                assertThatThrownBy(() -> guard.send(message())).isInstanceOf(MailException.class);
                assertThat((System.nanoTime() - start) / 1_000_000)
                        .as("one send bounded by the JavaMail timeouts")
                        .isLessThan(1_500);
            }
            assertThat(guard.state()).isEqualTo(CircuitBreaker.State.OPEN);
            int connections = accepted.size();

            long start = System.nanoTime();
            assertThatThrownBy(() -> guard.send(message())).isInstanceOf(CallNotPermittedException.class);
            assertThat((System.nanoTime() - start) / 1_000_000)
                    .as("refused at once")
                    .isLessThan(100);
            Thread.sleep(100);
            assertThat(accepted).as("no connection while open").hasSize(connections);

            assertThat(meters.get("resilience4j.circuitbreaker.state")
                            .tag("name", "smtp")
                            .tag("state", "open")
                            .gauge()
                            .value())
                    .isEqualTo(1.0);
            assertThat(meters.get("resilience4j.circuitbreaker.not.permitted.calls")
                            .tag("name", "smtp")
                            .counter()
                            .count())
                    .isEqualTo(1.0);
            for (Socket s : accepted) s.close();
        }
    }

    @Test
    void openBreakerRecoversAfterTheWaitOnceTrialSendsSucceed() throws Exception {
        var relay = mock(JavaMailSender.class);
        var guard = new GuardedMailSender(relay, props(Duration.ofMillis(300), 4, Duration.ofMillis(100)), null);

        doThrow(new MailSendException("relay down")).when(relay).send(any(SimpleMailMessage.class));
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> guard.send(message())).isInstanceOf(MailSendException.class);
        }
        assertThat(guard.state()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThatThrownBy(() -> guard.send(message())).isInstanceOf(CallNotPermittedException.class);

        Thread.sleep(400);
        doNothing().when(relay).send(any(SimpleMailMessage.class));
        guard.send(message()); // trial 1 (half open)
        guard.send(message()); // trial 2 closes it
        assertThat(guard.state()).isEqualTo(CircuitBreaker.State.CLOSED);
        verify(relay, times(7)).send(any(SimpleMailMessage.class));
    }

    @Test
    void messageProblemsDoNotOpenTheBreaker() {
        var relay = mock(JavaMailSender.class);
        var guard = new GuardedMailSender(relay);
        doThrow(new MailParseException("bad address")).when(relay).send(any(SimpleMailMessage.class));
        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> guard.send(message())).isInstanceOf(MailParseException.class);
        }
        assertThat(guard.state()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void bulkheadTurnsAwayExtraSendersWithoutCountingAgainstTheRelay() throws Exception {
        var relay = mock(JavaMailSender.class);
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(2);
        doAnswer(inv -> {
                    entered.countDown();
                    release.await(5, TimeUnit.SECONDS);
                    return null;
                })
                .when(relay)
                .send(any(SimpleMailMessage.class));
        var guard = new GuardedMailSender(relay, props(Duration.ofMinutes(1), 2, Duration.ofMillis(50)), null);

        Thread a = Thread.ofPlatform().start(() -> guard.send(message()));
        Thread b = Thread.ofPlatform().start(() -> guard.send(message()));
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();

        long start = System.nanoTime();
        assertThatThrownBy(() -> guard.send(message())).isInstanceOf(BulkheadFullException.class);
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(500);

        release.countDown();
        a.join();
        b.join();
        assertThat(guard.state()).isEqualTo(CircuitBreaker.State.CLOSED);
        verify(relay, times(2)).send(any(SimpleMailMessage.class));
    }

    @SuppressWarnings("unchecked")
    static ObjectProvider<io.micrometer.core.instrument.MeterRegistry> provider(SimpleMeterRegistry meters) {
        ObjectProvider<io.micrometer.core.instrument.MeterRegistry> p = mock(ObjectProvider.class);
        org.mockito.Mockito.when(p.getIfAvailable()).thenReturn(meters);
        return p;
    }
}
