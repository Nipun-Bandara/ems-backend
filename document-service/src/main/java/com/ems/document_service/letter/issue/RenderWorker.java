package com.ems.document_service.letter.issue;

import com.ems.document_service.letter.issue.LetterIssueService.Work;
import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs queued PDF renders: render, store create-only, read the stored object back and check it,
 * then record its hash. An attempt is bounded by {@code timeout}; failures are retried with
 * backoff up to {@code max-attempts}. Renders live in the database, so a restart loses nothing,
 * and a retry after a crash finds the object the earlier attempt stored instead of replacing it.
 *
 * <p>Rendering never changes the request's status: a render is only a candidate until HR issues
 * it. Logs carry ids and failure codes only, never letter text.
 */
@Component
@EnableConfigurationProperties(RenderProperties.class)
public class RenderWorker implements DisposableBean {
    private static final Logger log = LoggerFactory.getLogger(RenderWorker.class);
    private static final int PER_TICK = 10;

    static class RenderFailure extends Exception {
        final String code;
        final boolean retryable;

        RenderFailure(String code, String message, boolean retryable) {
            super(message);
            this.code = code;
            this.retryable = retryable;
        }
    }

    private final LetterIssueService service;
    private final LetterPdfRenderer renderer;
    private final LetterPdfStore store;
    private final RenderProperties props;
    private final ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor();

    public RenderWorker(
            LetterIssueService service, LetterPdfRenderer renderer, LetterPdfStore store, RenderProperties props) {
        this.service = service;
        this.renderer = renderer;
        this.store = store;
        this.props = props;
    }

    @Scheduled(
            fixedDelayString = "${ems.letters.render.poll-interval:2s}",
            initialDelayString = "${ems.letters.render.poll-interval:2s}")
    public void tick() {
        if (!props.workerEnabled()) return;
        try {
            runOnce();
        } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException e) {
            log.warn(
                    "Letter render worker could not reach the database: {}",
                    e.getClass().getSimpleName());
        }
    }

    public int runOnce() {
        int reaped = service.reapExhausted();
        if (reaped > 0) log.warn("Failed {} letter render(s) whose worker stopped", reaped);
        int ran = 0;
        while (ran < PER_TICK) {
            var work = service.claim();
            if (work.isEmpty()) break;
            attempt(work.get());
            ran++;
        }
        return ran;
    }

    private void attempt(Work w) {
        var job = w.render();
        try {
            var future = calls.submit(() -> renderAndStore(w));
            Stored stored;
            try {
                stored = future.get(props.timeout().toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                throw new RenderFailure("timeout", "Rendering or storing the PDF took too long", true);
            } catch (ExecutionException e) {
                if (e.getCause() instanceof RenderFailure f) throw f;
                throw new RenderFailure("render_error", "The PDF could not be produced", true);
            }
            boolean done = service.complete(w, stored.sha256(), stored.size(), stored.pages(), stored.generatedAt());
            log.info(
                    "Letter render {} for request {} (draft v{}, attempt {}): {}",
                    job.id(),
                    w.requestId(),
                    job.draftVersion(),
                    job.attempts(),
                    done ? "stored and verified" : "result discarded (lease lost)");
        } catch (RenderFailure e) {
            boolean recorded = service.fail(job.id(), w.leaseToken(), e.code, e.getMessage(), e.retryable);
            log.warn(
                    "Letter render {} for request {} (attempt {}/{}) failed: {}{}",
                    job.id(),
                    w.requestId(),
                    job.attempts(),
                    job.maxAttempts(),
                    e.code,
                    recorded ? "" : " (lease lost; ignored)");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            // Unexpected: leave it RUNNING; its lease expires and it is retried or failed.
            log.error(
                    "Letter render {} hit an unexpected error: {}",
                    job.id(),
                    e.getClass().getSimpleName());
        }
    }

    record Stored(String sha256, long size, int pages, Instant generatedAt) {}

    private Stored renderAndStore(Work w) throws RenderFailure {
        Instant generatedAt = Instant.now();
        byte[] pdf;
        try {
            pdf = renderer.render(service.content(w, LocalDate.ofInstant(generatedAt, props.zoneId())));
        } catch (IllegalArgumentException e) {
            // The text itself cannot be printed: retrying cannot help.
            throw new RenderFailure("unprintable", e.getMessage(), false);
        } catch (RuntimeException e) {
            throw new RenderFailure("render_error", "The PDF could not be produced", true);
        }
        if (pdf.length > LetterPdfStore.MAX_BYTES) throw new RenderFailure("too_large", "The PDF is too large", false);
        try {
            if (!store.putIfAbsent(w.objectKey(), pdf))
                log.info(
                        "Letter render {}: an earlier attempt already stored the PDF; verifying it",
                        w.render().id());
            // Read back what is actually stored (ours or an earlier attempt's) and check it.
            byte[] stored = store.read(w.objectKey());
            var verified = service.verify(w, stored);
            return new Stored(LetterIssueService.sha256(stored), stored.length, verified.pages(), generatedAt);
        } catch (LetterPdfStore.StorageUnavailable e) {
            throw new RenderFailure("storage_unavailable", e.getMessage(), true);
        } catch (IllegalStateException e) {
            throw new RenderFailure("verification_failed", e.getMessage(), true);
        }
    }

    @Override
    public void destroy() {
        calls.shutdownNow();
    }
}
