package com.blockstats.tax.delegate;

import com.blockstats.tax.gcp.auth.GCPIdTokenProvider;
import com.blockstats.tax.properties.UserServiceApiProperties;
import com.blockstats.tax.properties.UserServiceClientProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Repository;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.Date;
import java.util.UUID;

import static com.blockstats.commons.constants.HeaderConstants.*;
import static com.blockstats.tax.constant.Constants.USER_WEB_CLIENT;
import static org.springframework.http.HttpHeaders.AUTHORIZATION;

/**
 * Service-to-service check against user-service's canonical-id resolver - lets
 * CanonicalIdentityInterceptor rewrite the request's userId to the one permanent account for this
 * person before any tax-report lookup runs, so nothing needs to move when Firebase issues a new
 * UID for the same email (same convention as AccountantAccessCheckDelegate).
 */
@Repository
@Slf4j
public class CanonicalIdentityCheckDelegate {

    private final UserServiceApiProperties userServiceApiProperties;
    private final WebClient webClient;
    private final GCPIdTokenProvider gcpIdTokenProvider;
    private final UserServiceClientProperties userServiceClientProperties;

    public CanonicalIdentityCheckDelegate(UserServiceApiProperties userServiceApiProperties,
                                           @Qualifier(USER_WEB_CLIENT) WebClient webClient,
                                           GCPIdTokenProvider gcpIdTokenProvider,
                                           UserServiceClientProperties userServiceClientProperties) {
        this.userServiceApiProperties = userServiceApiProperties;
        this.webClient = webClient;
        this.gcpIdTokenProvider = gcpIdTokenProvider;
        this.userServiceClientProperties = userServiceClientProperties;
    }

    public String resolve(String userId, String email) {
        try {
            String canonicalUserId = webClient
                    .get()
                    .uri(uriBuilder -> {
                        uriBuilder.path(userServiceApiProperties.getCanonicalIdResource());
                        uriBuilder.queryParam("userId", userId);
                        if (email != null) {
                            uriBuilder.queryParam("email", email);
                        }
                        return uriBuilder.build();
                    })
                    .header(AUTHORIZATION, "Bearer " + gcpIdTokenProvider.getIdToken(userServiceClientProperties.getBaseUrl()))
                    .header(X_CORRELATION_ID, UUID.randomUUID().toString())
                    .header(X_CLIENT_APP_ID, userServiceApiProperties.getClientAppId())
                    .header(X_REQUEST_DATE, new Date().toString())
                    .retrieve()
                    .bodyToMono(String.class)
                    .block();
            return canonicalUserId != null ? canonicalUserId : userId;
        } catch (Exception e) {
            log.warn("canonical identity resolution failed for userId {}, proceeding with raw id", userId, e);
            return userId;
        }
    }
}
