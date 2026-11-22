package com.blockstats.tax.api.controller;

import com.blockstats.commons.api.authorization.bean.UserContext;
import com.blockstats.commons.exception.InsufficientPlanException;
import com.blockstats.commons.exception.RequestProcessingException;
import com.blockstats.common.tax.bo.TaxBO;
import com.blockstats.common.tax.dto.TaxFinancialYearDto;
import com.blockstats.common.tax.factory.TaxServiceFactory;
import com.blockstats.common.tax.service.TaxConfigurationService;
import com.blockstats.enums.CostBasisType;
import com.blockstats.response.UserPreferencesResponse;
import com.blockstats.tax.delegate.FetchUserPreferenceDelegate;
import com.blockstats.tax.service.UserSubscriptionValidationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import static com.blockstats.tax.constant.Constants.BASIC_TAX_SERVICE;
import static com.blockstats.tax.constant.Constants.SUBSCRIPTION_TAX_SERVICE;
import static com.blockstats.tax.constant.Constants.TAX_REFRESH_THREAD_POOL;

/**
 * No end-user auth here (same convention as user-service's
 * UserPreferencesControllerInternal) - callers are other backend services on the private
 * network (archival-service after a wallet delete/archive, tracking-service after a wallet
 * sync completes), not the public gateway. There is no live user JWT in those triggers - a
 * wallet add/remove runs fully in the background and may well complete after the user has
 * closed their browser - so this reconstructs just enough of what the gateway would normally
 * decode (userId, userType - see UserPreferencesBuilder/UserEntity.userType, the Mongo-backed
 * value that Firebase's "ut" custom claim mirrors) to drive the exact same subscription-aware
 * refresh path as the user-facing GET /v1/tax/refresh.
 */
@Slf4j
@RestController
@RequestMapping("/v1/tax/internal")
public class TaxControllerInternal {

    private final TaxServiceFactory taxServiceFactory;
    private final TaxConfigurationService taxConfigurationService;
    private final FetchUserPreferenceDelegate fetchUserPreferenceDelegate;
    private final UserSubscriptionValidationService userSubscriptionValidationService;
    private final Executor executor;

    public TaxControllerInternal(TaxServiceFactory taxServiceFactory,
                                  TaxConfigurationService taxConfigurationService,
                                  FetchUserPreferenceDelegate fetchUserPreferenceDelegate,
                                  UserSubscriptionValidationService userSubscriptionValidationService,
                                  @Qualifier(TAX_REFRESH_THREAD_POOL) Executor executor) {
        this.taxServiceFactory = taxServiceFactory;
        this.taxConfigurationService = taxConfigurationService;
        this.fetchUserPreferenceDelegate = fetchUserPreferenceDelegate;
        this.userSubscriptionValidationService = userSubscriptionValidationService;
        this.executor = executor;
    }

    /**
     * Triggered after a wallet add/remove/archive completes, instead of waiting for the user to
     * click the manual "Refresh" button on the Tax page. Refreshes every enabled financial year
     * for the user's country so a wallet change doesn't leave a prior year's already-generated
     * summary silently stale - cheap no-op for years with no data either way.
     */
    @PostMapping("/refresh")
    public ResponseEntity<String> refreshAllFinancialYears(@RequestParam("userId") String userId,
                                                            @RequestParam(name = "country", defaultValue = "USA", required = false) String country) {
        UserContext userContext = new UserContext();
        userContext.setUserId(userId);
        UserPreferencesResponse userPreferencesResponse;
        try {
            userPreferencesResponse = this.fetchUserPreferenceDelegate.execute(taxBOForPreferenceLookup(userId));
            if (Objects.isNull(userPreferencesResponse)) {
                throw new RequestProcessingException("Invalid User data received");
            }
            userContext.setUserType(userPreferencesResponse.getUserType());
            CostBasisType costBasisType = CostBasisType.fromValue(userPreferencesResponse.getCostBasisType());
            userPreferencesResponse.setCostBasisType(costBasisType.value());
        } catch (Exception e) {
            // A user with no costBasisType/preferences set yet (e.g. never finished onboarding)
            // has nothing to refresh - log and skip rather than failing the caller (archival-
            // service/tracking-service), whose own operation already succeeded independently.
            log.warn("Skipping tax refresh for userId:{} - unable to resolve user preferences", userId, e);
            return ResponseEntity.ok("Skipped - unable to resolve user preferences");
        }

        List<TaxFinancialYearDto> financialYears = this.taxConfigurationService.getTaxConfiguration(country)
                .getFinancialYears().values().stream()
                .filter(TaxFinancialYearDto::isEnabled)
                .toList();

        // Each year is dispatched independently via CompletableFuture.runAsync so this request
        // returns immediately (the caller - archival-service/tracking-service's fire-and-forget
        // delegates - doesn't wait for the response body, but does have a short client-side
        // timeout; blocking here for all 6 years in turn made a single call take minutes and
        // started timing out/piling up against this service's single Cloud Run instance,
        // confirmed live). Deliberately bypasses createInitialStatusRecordDelegate's per-user
        // "already in progress" gate (used by the single-year, human-driven GET /v1/tax/refresh
        // button) - that gate is keyed by userId alone, not userId+financialYear, since it only
        // ever expected one refresh in flight per user at a time; looping it across all 6
        // financial years meant every year after the first got silently skipped as "already in
        // progress" (confirmed live: only the first year in iteration order ever actually
        // refreshed). Calling refreshTaxSummary directly, with no tracking record/dedup
        // involved, sidesteps that assumption entirely - safe here because this endpoint is only
        // ever called by trusted backend services for a one-off batch, never repeatedly by a
        // human clicking a button.
        for (TaxFinancialYearDto financialYear : financialYears) {
            CompletableFuture.runAsync(() -> {
                try {
                    refreshOneFinancialYear(userId, country, financialYear, userContext, userPreferencesResponse);
                } catch (Exception e) {
                    log.error("Tax refresh trigger failed for userId:{} country:{} financialYear:{}", userId, country, financialYear.getName(), e);
                }
            }, executor);
        }
        return ResponseEntity.ok("Triggered refresh for " + financialYears.size() + " financial year(s)");
    }
    private void refreshOneFinancialYear(String userId, String country, TaxFinancialYearDto financialYear,
                                          UserContext userContext, UserPreferencesResponse userPreferencesResponse) {
        TaxBO taxBO = TaxBO.builder()
                .correlationId(UUID.randomUUID().toString())
                .requestDate(String.valueOf(System.currentTimeMillis()))
                .userId(userId)
                .country(country)
                .financialYear(financialYear)
                .build();
        // Set rather than built-in, matching TaxController.buildTaxBO's own pattern for these
        // two fields (same TaxBO class, same already-looked-up preferences).
        taxBO.setCostBasisType(userPreferencesResponse.getCostBasisType());
        taxBO.setCurrency(userPreferencesResponse.getPreferredCurrency());

        try {
            this.userSubscriptionValidationService.validate(userContext, taxBO);
            taxServiceFactory.getTaxService(SUBSCRIPTION_TAX_SERVICE.concat(country)).refreshTaxSummary(taxBO);
        } catch (InsufficientPlanException e) {
            taxServiceFactory.getTaxService(BASIC_TAX_SERVICE.concat(country)).refreshTaxSummary(taxBO);
        }
    }

    private TaxBO taxBOForPreferenceLookup(String userId) {
        return TaxBO.builder()
                .correlationId(UUID.randomUUID().toString())
                .requestDate(String.valueOf(System.currentTimeMillis()))
                .userId(userId)
                .build();
    }

}
