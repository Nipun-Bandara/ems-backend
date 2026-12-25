package com.ems.document_service.letter.generation;

import com.ems.document_service.letter.generation.LetterDraftGenerator.GenerationException;
import com.ems.document_service.letter.generation.LetterDraftGenerator.Kind;
import com.ems.document_service.letter.generation.LetterGenerationService.Work;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs queued generation jobs. Each attempt is bounded by {@code timeout}; a timed-out or failed
 * attempt is requeued with backoff until {@code max-attempts}, then the request moves to
 * GENERATION_FAILED, from where HR can try again (with the template generator if the AI
 * provider is down). Jobs live in the database, so a restart loses nothing: a job whose worker
 * died is taken over when its lease expires.
 *
 * <p>Logs carry ids, generator kind and failure codes only: never prompts, draft text, facts
 * or credentials.
 */
@Component
public class GenerationWorker implements DisposableBean {
    private static final Logger log = LoggerFactory.getLogger(GenerationWorker.class);
    private static final int PER_TICK = 10;

    private final LetterGenerationService service;
    private final TemplateDraftGenerator template;
    private final GenerationConfig.AiDrafting ai;
    private final GenerationProperties props;
    private final ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor();

    public GenerationWorker(
            LetterGenerationService service,
            TemplateDraftGenerator template,
            GenerationConfig.AiDrafting ai,
            GenerationProperties props) {
        this.service = service;
        this.template = template;
        this.ai = ai;
        this.props = props;
    }

    @Scheduled(
            fixedDelayString = "${ems.letters.generation.poll-interval:2s}",
            initialDelayString = "${ems.letters.generation.poll-interval:2s}")
    public void tick() {
        if (!props.workerEnabled()) return;
        try {
            runOnce();
        } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException e) {
            // Database unavailable: try again on the next tick.
            log.warn(
                    "Letter generation worker could not reach the database: {}",
                    e.getClass().getSimpleName());
        }
    }

    /** Processes due jobs one by one. Returns how many attempts ran. */
    public int runOnce() {
        int reaped = service.reapExhausted();
        if (reaped > 0) log.warn("Failed {} letter generation job(s) whose worker stopped", reaped);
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
        var job = w.job();
        try {
            LetterDraftGenerator generator = job.generator() == Kind.AI
                    ? ai.generator()
                            .orElseThrow(() -> new GenerationException(
                                    "ai_unavailable", "AI-assisted drafting is not configured", false))
                    : template;
            var input = service.input(w);
            var future = calls.submit(() -> generator.generate(input));
            LetterDraftGenerator.Result result;
            try {
                result = future.get(props.timeout().toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                throw new GenerationException("timeout", "The generator did not answer in time", true);
            } catch (ExecutionException e) {
                if (e.getCause() instanceof GenerationException g) throw g;
                throw new GenerationException("generator_error", "The generator failed", true);
            }
            if (generator.kind() == Kind.AI) {
                List<String> problems = DraftRules.validateGenerated(
                        result.fields(), input.allowedPlaceholders(), input.requiredPlaceholders());
                if (!problems.isEmpty())
                    throw new GenerationException(
                            "validation_failed", "The AI draft was rejected: " + String.join("; ", problems), true);
            }
            String body;
            try {
                body = DraftRules.render(result.fields(), w.approved(), w.recipient(), w.purpose());
            } catch (IllegalStateException e) {
                throw new GenerationException("render_failed", e.getMessage(), false);
            }
            boolean done = service.complete(w, result, body);
            log.info(
                    "Letter generation job {} for request {} ({}, attempt {}): {}",
                    job.id(),
                    job.requestId(),
                    job.generator(),
                    job.attempts(),
                    done ? "draft ready" : "result discarded (lease lost or request changed)");
        } catch (GenerationException e) {
            boolean recorded = service.fail(job.id(), w.leaseToken(), e.code(), e.getMessage(), e.retryable());
            log.warn(
                    "Letter generation job {} for request {} ({}, attempt {}/{}) failed: {}{}",
                    job.id(),
                    job.requestId(),
                    job.generator(),
                    job.attempts(),
                    job.maxAttempts(),
                    e.code(),
                    recorded ? "" : " (lease lost; ignored)");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            // Unexpected: leave the job RUNNING; its lease expires and it is retried or failed.
            log.error(
                    "Letter generation job {} hit an unexpected error: {}",
                    job.id(),
                    e.getClass().getSimpleName());
        }
    }

    @Override
    public void destroy() {
        calls.shutdownNow();
    }
}
