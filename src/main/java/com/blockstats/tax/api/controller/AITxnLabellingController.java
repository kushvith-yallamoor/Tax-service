package com.blockstats.tax.api.controller;

import com.blockstats.commons.api.authorization.bean.UserContext;
import com.blockstats.commons.constants.StatsConstants;
import com.blockstats.commons.stats.StatsCollector;
import com.blockstats.response.AiLabelQuotaResponse;
import com.blockstats.tax.bo.AITxnLabellingBO;
import com.blockstats.tax.repository.AiLabelingPreferenceEntity;
import com.blockstats.tax.repository.AiLabelingPreferenceRepository;
import com.blockstats.tax.service.AITxnLabellingService;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Date;

import static com.blockstats.commons.constants.HeaderConstants.*;
import static com.blockstats.commons.constants.MDCConstants.*;

@Slf4j
@RestController
@RequestMapping("/v1/aiTxnLabelling")
@AllArgsConstructor
public class AITxnLabellingController {

    private final AITxnLabellingService aiTxnLabellingService;
    private final AiLabelingPreferenceRepository aiLabelingPreferenceRepository;

    @GetMapping
    public ResponseEntity<String> aiTxnLabelling(@RequestHeader HttpHeaders httpHeaders,
                                                 @AuthenticationPrincipal UserContext userContext) {
        this.setMDCInfo(httpHeaders, userContext.getUserId());
        StatsCollector.putInCurrentSession(StatsConstants.EVENT, "AI_TXN_LABELLING");
        AITxnLabellingBO aiTxnLabellingBO = this.buildAITxnLabellingBO(httpHeaders, userContext);
        aiTxnLabellingService.invoke(aiTxnLabellingBO);
        return ResponseEntity.status(HttpStatus.CREATED).body("Initiated AI Labelling for Txns");
    }

    /** How much of the user's plan AI-labeling allowance is left - for the Transactions page's remaining-count display. */
    @GetMapping("/quota")
    public ResponseEntity<AiLabelQuotaResponse> getQuota(@RequestHeader HttpHeaders httpHeaders,
                                                          @AuthenticationPrincipal UserContext userContext) {
        AITxnLabellingBO aiTxnLabellingBO = this.buildAITxnLabellingBO(httpHeaders, userContext);
        return ResponseEntity.ok(aiTxnLabellingService.aiLabelQuota(aiTxnLabellingBO));
    }

    /**
     * Stops this user's background labelling job (AITxnLabellingScheduler). Labels already written
     * stay; nothing more is sent to the AI until /resume is called again.
     */
    @PostMapping("/pause")
    public ResponseEntity<Void> pause(@AuthenticationPrincipal UserContext userContext) {
        AiLabelingPreferenceEntity entity = this.loadOrCreate(userContext.getUserId());
        if (entity.isEnabled()) {
            entity.setFinishedReason("CANCELLED");
            entity.setFinishedAt(new Date());
        }
        entity.setEnabled(false);
        entity.setUpdatedAt(new Date());
        this.aiLabelingPreferenceRepository.save(entity).block();
        return ResponseEntity.ok().build();
    }

    /**
     * Starts (or restarts) a background labelling job for this user. The work is done by
     * AITxnLabellingScheduler on the server, so it carries on after the user leaves the
     * Transactions page or closes the browser, until the backlog is empty, the plan allowance is
     * used up, or /pause is called.
     */
    @PostMapping("/resume")
    public ResponseEntity<Void> resume(@RequestHeader HttpHeaders httpHeaders,
                                       @AuthenticationPrincipal UserContext userContext) {
        // The scheduler has no JWT to resolve the plan with, so the allowance is recorded now.
        AiLabelQuotaResponse quota = this.aiTxnLabellingService.aiLabelQuota(this.buildAITxnLabellingBO(httpHeaders, userContext));
        AiLabelingPreferenceEntity entity = this.loadOrCreate(userContext.getUserId());
        Date now = new Date();
        entity.setEnabled(true);
        entity.setStartedAt(now);
        entity.setUpdatedAt(now);
        entity.setQuotaTotal((long) quota.getTotal());
        entity.setFinishedReason(null);
        entity.setFinishedAt(null);
        this.aiLabelingPreferenceRepository.save(entity).block();
        return ResponseEntity.ok().build();
    }

    /**
     * Whether a background labelling job is running for this user, how many never-attempted
     * transactions it still has to go through, and why the last job stopped. A user who never
     * started a job reports enabled=false (this used to default to true, back when nothing read it).
     */
    @GetMapping("/preference")
    public ResponseEntity<AiLabellingPreferenceResponse> getPreference(@AuthenticationPrincipal UserContext userContext) {
        AiLabelingPreferenceEntity entity = this.aiLabelingPreferenceRepository.findByUserId(userContext.getUserId())
                .blockOptional()
                .orElse(null);
        AiLabellingPreferenceResponse response = new AiLabellingPreferenceResponse();
        response.setEnabled(entity != null && entity.isEnabled());
        response.setFinishedReason(entity != null ? entity.getFinishedReason() : null);
        response.setPendingCount(this.aiTxnLabellingService.countFreshBacklog(userContext.getUserId()));
        return ResponseEntity.ok(response);
    }

    private AiLabelingPreferenceEntity loadOrCreate(String userId) {
        return this.aiLabelingPreferenceRepository.findByUserId(userId)
                .blockOptional()
                .orElseGet(() -> {
                    AiLabelingPreferenceEntity newEntity = new AiLabelingPreferenceEntity();
                    newEntity.setUserId(userId);
                    return newEntity;
                });
    }

    @Getter
    @Setter
    public static class AiLabellingPreferenceResponse {
        private boolean enabled;
        private long pendingCount;
        private String finishedReason;
    }

    private void setMDCInfo(HttpHeaders headers, String userId) {
        MDC.put(MDC_CORRELATION_ID, headers.getFirst(X_CORRELATION_ID));
        MDC.put(MDC_REQUEST_ID, headers.getFirst(X_REQUEST_ID));
        MDC.put(MDC_CREATED_TIME, headers.getFirst(X_REQUEST_DATE));
        MDC.put(CLIENT_APP_ID, headers.getFirst(X_CLIENT_APP_ID));
        MDC.put(MDC_USER_ID, String.format(MDC_USER_ID_FORMAT, userId));
        MDC.put(MDC_SOURCE, "AI_TXN_LABELLING");
    }

    private AITxnLabellingBO buildAITxnLabellingBO(HttpHeaders headers, UserContext userContext) {
        return AITxnLabellingBO
                .builder()
                .correlationId(headers.getFirst(X_CORRELATION_ID))
                .clientAppId(headers.getFirst(X_CLIENT_APP_ID))
                .requestDate(headers.getFirst(X_REQUEST_DATE))
                .userId(userContext.getUserId())
                .userType(userContext.getUserType())
                .roles(userContext.getRoles())
                .build();
    }
}
