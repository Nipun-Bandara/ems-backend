package com.ems.notification_service.mail;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedBulkheadMetrics;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.mail.internet.MimeMessage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.mail.MailParseException;
import org.springframework.mail.MailPreparationException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

/**
 * Every email this service sends goes through here, to the {@link JavaMailSender} Boot
 * configures from {@code spring.mail.*}.
 *
 * <ul>
 *   <li><b>Timeouts</b> are JavaMail's own ({@code connectiontimeout}, {@code timeout},
 *       {@code writetimeout}, 5s each in application.yml), so one send is bounded.
 *   <li><b>Bulkhead</b>: at most {@code max-concurrent} sends at once. Senders run on Rabbit
 *       listener threads and on the scheduler thread the outbox poller also uses; a relay
 *       that has gone slow can hold only that many of them.
 *   <li><b>Circuit breaker</b> ({@value #NAME}): once enough sends fail, further sends are
 *       refused at once with {@code CallNotPermittedException} instead of each waiting out the
 *       timeouts. After {@code open-wait} a few trial sends decide whether it closes again.
 * </ul>
 *
 * <p>There is no retry here. A refused or failed send throws, and the caller's own,
 * already bounded, recovery applies: the delivery pollers record the error and back off
 * (persisted, so nothing is lost and the row is marked sent only after a send succeeds),
 * and an event consumer's message is retried by the broker and then parked. Adding a client
 * retry would multiply those attempts.
 *
 * <p>Message problems (an address that does not parse, a message that cannot be built) say
 * nothing about the relay and do not count towards opening the breaker.
 */
@Component
@EnableConfigurationProperties(MailResilienceProperties.class)
public class GuardedMailSender {
    public static final String NAME = "smtp";

    private final JavaMailSender delegate;
    private final CircuitBreaker breaker;
    private final Bulkhead bulkhead;

    @Autowired
    public GuardedMailSender(
            JavaMailSender delegate, MailResilienceProperties props, ObjectProvider<MeterRegistry> meters) {
        this.delegate = delegate;
        CircuitBreakerRegistry breakers = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(props.slidingWindowSize())
                .minimumNumberOfCalls(props.minimumCalls())
                .failureRateThreshold(props.failureRateThreshold())
                .waitDurationInOpenState(props.openWait())
                .permittedNumberOfCallsInHalfOpenState(props.halfOpenCalls())
                .automaticTransitionFromOpenToHalfOpenEnabled(false)
                .ignoreExceptions(MailParseException.class, MailPreparationException.class)
                .build());
        BulkheadRegistry bulkheads = BulkheadRegistry.of(BulkheadConfig.custom()
                .maxConcurrentCalls(props.maxConcurrent())
                .maxWaitDuration(props.maxWait())
                .build());
        this.breaker = breakers.circuitBreaker(NAME);
        this.bulkhead = bulkheads.bulkhead(NAME);
        MeterRegistry registry = meters == null ? null : meters.getIfAvailable();
        if (registry != null) {
            // resilience4j_circuitbreaker_* and resilience4j_bulkhead_*, tagged name="smtp".
            TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(breakers).bindTo(registry);
            TaggedBulkheadMetrics.ofBulkheadRegistry(bulkheads).bindTo(registry);
        }
    }

    /** Default limits and no metrics; for tests that build a sender by hand. */
    public GuardedMailSender(JavaMailSender delegate) {
        this(delegate, MailResilienceProperties.defaults(), null);
    }

    public MimeMessage createMimeMessage() {
        return delegate.createMimeMessage();
    }

    public void send(MimeMessage message) {
        guarded(() -> delegate.send(message));
    }

    public void send(SimpleMailMessage message) {
        guarded(() -> delegate.send(message));
    }

    public CircuitBreaker.State state() {
        return breaker.getState();
    }

    private void guarded(Runnable send) {
        // Bulkhead outside the breaker: a send turned away for lack of a slot never reached
        // the relay, so it must not count as the relay failing.
        Bulkhead.decorateRunnable(bulkhead, CircuitBreaker.decorateRunnable(breaker, send))
                .run();
    }
}
