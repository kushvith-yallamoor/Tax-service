package com.blockstats.tax.repository;

import org.springframework.data.mongodb.repository.Query;
import org.springframework.data.mongodb.repository.ReactiveMongoRepository;
import org.springframework.data.mongodb.repository.Update;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Repository
public interface AiLabelingPreferenceRepository extends ReactiveMongoRepository<AiLabelingPreferenceEntity, String> {
    Mono<AiLabelingPreferenceEntity> findByUserId(String userId);

    // Users with a background labelling job currently running - the scheduler's worklist.
    Flux<AiLabelingPreferenceEntity> findAllByEnabledTrue();

    // Atomically takes this user's running job for one scheduler pass: succeeds (returns 1) only
    // if the job is enabled and no other instance holds an unexpired lease on it.
    @Query("{ '_id': ?0, 'enabled': true, '$or': [ { 'leaseUntil': null }, { 'leaseUntil': { '$lt': ?1 } } ] }")
    @Update("{ '$set': { 'leaseUntil': ?2 } }")
    Mono<Long> claimLease(String userId, java.util.Date now, java.util.Date leaseUntil);

    @Query("{ '_id': ?0 }")
    @Update("{ '$unset': { 'leaseUntil': '' } }")
    Mono<Long> releaseLease(String userId);
}
