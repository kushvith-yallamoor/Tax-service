package com.blockstats.tax.repository;

import lombok.Getter;
import lombok.Setter;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.Date;

@Getter
@Setter
@Document(collection = "ai-labeling-preferences")
public class AiLabelingPreferenceEntity {

    @Id
    private String userId;
    // true while a background labelling job is running for this user (set by /resume, cleared by
    // /pause or by AITxnLabellingScheduler when the job finishes).
    private boolean enabled;
    private Date updatedAt;
    // When the current job was started - the scheduler stops a job that has run for too long.
    private Date startedAt;
    // The plan's AI-label allowance at the moment the job was started. The scheduler has no JWT
    // to look the plan up with, so the request that starts the job records it here.
    private Long quotaTotal;
    // Why the last job stopped: COMPLETED, QUOTA_EXHAUSTED, NO_PROGRESS, EXPIRED or CANCELLED.
    private String finishedReason;
    private Date finishedAt;
    // Set while one service instance is working on this job, so a second instance (the service
    // scales to several) skips it instead of labelling the same transactions again.
    private Date leaseUntil;
}
