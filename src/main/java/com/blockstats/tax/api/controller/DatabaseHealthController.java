package com.blockstats.tax.api.controller;

import static com.blockstats.common.mongo.metadata.constants.MetadataBeanNames.METADATA_REACTIVE_MONGO_TEMPLATE;
import static com.blockstats.common.mongo.userdata.constants.UserdataMongoBeanNames.USERDATA_REACTIVE_MONGO_TEMPLATE;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import lombok.extern.slf4j.Slf4j;

/**
 * Liveness check for Cloud Run: can THIS instance still get a connection from each of its
 * MongoDB pools and run a command on it?
 *
 * Why it exists: on several occasions a single tax-service instance lost the ability to get a
 * database connection and never got it back - every request that touched Mongo failed after 10s
 * ("Timed out after 10000 ms while waiting for a connection") for hours, until someone replaced
 * the instance by hand, while the other instance kept working (so the Tax Center failed for some
 * page loads and not others). Nothing inside the process ever noticed. Cloud Run's liveness probe
 * calls this endpoint; a run of consecutive failures makes Cloud Run restart just that instance,
 * which comes back with fresh pools. The probe goes through the same pools real requests use,
 * which is the point - a ping on a separate connection would stay green while the pool is stuck.
 *
 * Deliberately no auth and no gateway headers (see ApplicationSecurityConfiguration and
 * HeaderValidationFilter): Cloud Run's probe sends neither. It returns nothing but UP/DOWN per
 * database.
 */
@Slf4j
@RestController
@RequestMapping("/v1/tax/internal")
public class DatabaseHealthController {

    // Shorter than the pool's own 10s checkout wait and the probe's timeout, so a stuck pool is
    // reported as DOWN by this method rather than as a timed-out probe.
    private static final Duration PING_TIMEOUT = Duration.ofSeconds(6);

    private final ReactiveMongoTemplate userdataTemplate;
    private final ReactiveMongoTemplate metadataTemplate;

    public DatabaseHealthController(
            @Qualifier(USERDATA_REACTIVE_MONGO_TEMPLATE) ReactiveMongoTemplate userdataTemplate,
            @Qualifier(METADATA_REACTIVE_MONGO_TEMPLATE) ReactiveMongoTemplate metadataTemplate) {
        this.userdataTemplate = userdataTemplate;
        this.metadataTemplate = metadataTemplate;
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, String>> health() {
        Map<String, String> status = new LinkedHashMap<>();
        status.put("userdata", ping("userdata", userdataTemplate));
        status.put("metadata", ping("metadata", metadataTemplate));
        boolean up = status.values().stream().allMatch("UP"::equals);
        return ResponseEntity.status(up ? 200 : 503).body(status);
    }

    private String ping(String name, ReactiveMongoTemplate template) {
        try {
            template.executeCommand("{ ping: 1 }").block(PING_TIMEOUT);
            return "UP";
        } catch (RuntimeException e) {
            log.error("Database health check failed for {}: {}", name, e.toString());
            return "DOWN";
        }
    }
}
