package com.blockstats.tax.api.authorization;

import com.blockstats.commons.api.authorization.bean.UserContext;
import com.blockstats.commons.util.AuthUtil;
import com.blockstats.tax.delegate.CanonicalIdentityCheckDelegate;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Runs right after UserAuthorizationInterceptor and before AccountantActingAsInterceptor (so
 * acting-as always applies on top of the canonical account, never on top of a stray alias UID).
 * Rewrites the request's userId to the one permanent canonical account for this person if the UID
 * the request arrived under is a new or already-known alias - see user-service's
 * CanonicalIdentityService for why this exists and what "canonical" means here.
 */
@Slf4j
@AllArgsConstructor
public class CanonicalIdentityInterceptor implements HandlerInterceptor {

    private final CanonicalIdentityCheckDelegate canonicalIdentityCheckDelegate;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        // Controllers in this service get their UserContext two different, disconnected ways:
        // @AuthenticationPrincipal (AuthorizationRolesSetupFilter puts it on SecurityContextHolder
        // for every authenticated request) or @AuthorizeUser + AuthUtil.getUserContext(request)
        // (UserAuthorizationInterceptor only sets that request attribute when the handler method
        // carries @AuthorizeUser). TaxController's endpoints use the former with no @AuthorizeUser,
        // so AuthUtil.getUserContext always threw here, was swallowed, and the canonical rewrite
        // below silently never ran - confirmed live: a user's own request carried their raw,
        // non-canonical alias UID all the way into the tax report lookup, which then genuinely
        // doesn't exist in user-service's user records, surfacing as "update your CostBasisType"
        // instead of the real cause. Mutate whichever instance(s) this request actually has, since
        // either path - or both, when a handler happens to use both annotations - needs to see the
        // canonical id, not just the request-attribute copy.
        UserContext securityContextUser = resolveFromSecurityContext();
        UserContext attributeUser = resolveFromRequestAttribute(request);

        UserContext primary = securityContextUser != null ? securityContextUser : attributeUser;
        if (primary == null) {
            return true;
        }

        String canonicalUserId = canonicalIdentityCheckDelegate.resolve(primary.getUserId(), primary.getEmail());

        if (securityContextUser != null && !canonicalUserId.equals(securityContextUser.getUserId())) {
            securityContextUser.setUserId(canonicalUserId);
        }
        if (attributeUser != null && attributeUser != securityContextUser && !canonicalUserId.equals(attributeUser.getUserId())) {
            attributeUser.setUserId(canonicalUserId);
        }
        return true;
    }

    private UserContext resolveFromSecurityContext() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof UserContext userContext) {
            return userContext;
        }
        return null;
    }

    private UserContext resolveFromRequestAttribute(HttpServletRequest request) {
        try {
            return AuthUtil.getUserContext(request);
        } catch (Exception e) {
            return null;
        }
    }
}
