package com.blockstats.tax.service;

import com.blockstats.tax.repository.AiLabelingPreferenceEntity;
import com.blockstats.tax.repository.AiLabelingPreferenceRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Date;
import java.util.List;

/**
 * Runs AI transaction labelling on the server, so it no longer depends on a browser tab.
 * <p>
 * It used to be driven by the Transactions page: the page asked for one small batch, waited four
 * seconds, and asked again. Leaving the page or closing the browser stopped it. Now the page only
 * starts a job (POST /v1/aiTxnLabelling/resume) and this scheduler does the batches.
 * <p>
 * Opt-in only: a user is worked on only while their preference document has enabled=true, which
 * nothing but /resume sets. Having a backlog is not enough - labelling spends the user's plan
 * allowance and real AI calls, so it never starts on its own.
 * <p>
 * A job stops (enabled=false, with a finishedReason) when the never-attempted backlog is empty,
 * the plan allowance is used up, a batch makes no progress, or the job is older than
 * MAX_JOB_AGE. The user can stop it at any time with /pause.
 * <p>
 * Runs on Spring's single scheduling thread with a fixed delay, so batches never overlap within
 * one instance. The service scales to several instances, each with its own copy of this
 * scheduler, so a pass first takes a short lease on the job (claimLease) and other instances skip
 * it until the lease is released or expires.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AITxnLabellingScheduler {

    // Batches per user per tick: keeps one large backlog from starving other users' jobs.
    private static final int BATCHES_PER_USER_PER_TICK = 3;
    private static final long MAX_JOB_AGE_MS = Duration.ofHours(24).toMillis();
    // Longer than one pass can take (BATCHES_PER_USER_PER_TICK batches of up to ~4.5 minutes).
    private static final long LEASE_MS = Duration.ofMinutes(20).toMillis();

    private final AITxnLabellingService aiTxnLabellingService;
    private final AiLabelingPreferenceRepository aiLabelingPreferenceRepository;

    @Scheduled(initialDelayString = "${app.ai-labelling.scheduler-initial-delay-ms:90000}",
            fixedDelayString = "${app.ai-labelling.scheduler-delay-ms:10000}")
    public void run() {
        List<AiLabelingPreferenceEntity> jobs;
        try {
            jobs = this.aiLabelingPreferenceRepository.findAllByEnabledTrue().collectList().block(Duration.ofSeconds(20));
        } catch (Exception e) {
            log.error("AI labelling scheduler could not load running jobs", e);
            return;
        }
        if (jobs == null || jobs.isEmpty()) {
            return;
        }
        for (AiLabelingPreferenceEntity job : jobs) {
            String userId = job.getUserId();
            boolean claimed = false;
            try {
                // The service can scale to several instances, each running this scheduler. Only
                // the instance that takes the lease works on the job; the lease expires on its
                // own if that instance dies mid-pass.
                Date now = new Date();
                Long taken = this.aiLabelingPreferenceRepository
                        .claimLease(userId, now, new Date(now.getTime() + LEASE_MS))
                        .block(Duration.ofSeconds(10));
                claimed = taken != null && taken > 0;
                if (claimed) {
                    this.runJob(job);
                }
            } catch (Exception e) {
                // One user's failure (AI outage, Mongo hiccup) must not stop the others; the job
                // stays enabled and is retried on the next tick, bounded by MAX_JOB_AGE.
                log.error("AI labelling background batch failed for userId:{}", userId, e);
            } finally {
                if (claimed) {
                    try {
                        this.aiLabelingPreferenceRepository.releaseLease(userId).block(Duration.ofSeconds(10));
                    } catch (Exception e) {
                        log.warn("Could not release AI labelling lease for userId:{} (it expires on its own)", userId, e);
                    }
                }
            }
        }
    }

    private void runJob(AiLabelingPreferenceEntity job) {
        String userId = job.getUserId();
        Date startedAt = job.getStartedAt();
        // No startedAt means the document predates this scheduler (enabled=true used to be the
        // stored default for anyone who had ever toggled the preference). Only a job started
        // through /resume, which stamps startedAt, is ever worked on.
        if (startedAt == null || System.currentTimeMillis() - startedAt.getTime() > MAX_JOB_AGE_MS) {
            this.finish(userId, "EXPIRED");
            return;
        }
        long quotaTotal = job.getQuotaTotal() != null ? job.getQuotaTotal() : 0L;
        for (int batch = 0; batch < BATCHES_PER_USER_PER_TICK; batch++) {
            // Re-read each batch so a /pause issued a moment ago takes effect straight away.
            if (!this.isStillEnabled(userId)) {
                return;
            }
            long remainingQuota = this.aiTxnLabellingService.resolveRemainingQuota(userId, quotaTotal);
            if (remainingQuota <= 0) {
                this.finish(userId, "QUOTA_EXHAUSTED");
                return;
            }
            long before = this.aiTxnLabellingService.countFreshBacklog(userId);
            if (before <= 0) {
                this.finish(userId, "COMPLETED");
                return;
            }
            int attempted = this.aiTxnLabellingService.processFreshBatchBlocking(userId, remainingQuota);
            long after = this.aiTxnLabellingService.countFreshBacklog(userId);
            log.info("AI_LABEL_BACKGROUND userId={} attempted={} backlogBefore={} backlogAfter={}", userId, attempted, before, after);
            if (after <= 0) {
                this.finish(userId, "COMPLETED");
                return;
            }
            if (attempted == 0 || after >= before) {
                // Rows that can be neither labelled nor marked (for example no txnId) would
                // otherwise keep this job reading the same rows until it expired.
                this.finish(userId, "NO_PROGRESS");
                return;
            }
        }
    }

    private boolean isStillEnabled(String userId) {
        return this.aiLabelingPreferenceRepository.findByUserId(userId)
                .map(AiLabelingPreferenceEntity::isEnabled)
                .blockOptional(Duration.ofSeconds(10))
                .orElse(false);
    }

    private void finish(String userId, String reason) {
        AiLabelingPreferenceEntity entity = this.aiLabelingPreferenceRepository.findByUserId(userId)
                .blockOptional(Duration.ofSeconds(10))
                .orElse(null);
        if (entity == null || !entity.isEnabled()) {
            return;
        }
        Date now = new Date();
        entity.setEnabled(false);
        entity.setFinishedReason(reason);
        entity.setFinishedAt(now);
        entity.setUpdatedAt(now);
        this.aiLabelingPreferenceRepository.save(entity).block(Duration.ofSeconds(10));
        log.info("AI_LABEL_BACKGROUND_FINISHED userId={} reason={}", userId, reason);
    }
}
