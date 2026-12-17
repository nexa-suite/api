package com.nexa.api.bootstrap.runtime.boundaries;

import com.nexa.api.catalogcommercialpolicy.application.publicapi.CustomerTermsQuery;
import com.nexa.api.creditreceivables.application.publicapi.CreditEligibilitySource;
import com.nexa.api.customerbuyerrelationships.application.publicapi.CustomerAccountQuery;

import java.util.Objects;
import java.util.OptionalInt;

/** Composes BC-07 eligibility from BC-02 account locking and BC-03 customer terms. */
public final class TenantCreditEligibilitySourceFactory {
    private TenantCreditEligibilitySourceFactory() { }

    public static CreditEligibilitySource bindTo(CustomerAccountQuery tenantAccounts) {
        CustomerAccountQuery accounts = Objects.requireNonNull(tenantAccounts,
                "Tenant Customer Account query is required");
        CustomerTermsQuery terms = accounts instanceof CustomerTermsQuery query ? query : null;
        return new CreditEligibilitySource() {
            @Override
            public boolean isCreditAllowed(String tenantId, String workspaceId, String customerAccountId) {
                return allowsCredit(tenantId, workspaceId, customerAccountId);
            }

            @Override
            public boolean lockAndCheckCreditAllowed(String tenantId, String workspaceId, String customerAccountId) {
                return lockCreditTermDays(tenantId, workspaceId, customerAccountId).isPresent();
            }

            @Override
            public OptionalInt lockCreditTermDays(String tenantId, String workspaceId, String customerAccountId) {
                if (accounts.lockReference(tenantId, workspaceId, customerAccountId).isEmpty()) {
                    return OptionalInt.empty();
                }
                return creditTermDays(tenantId, workspaceId, customerAccountId);
            }

            private boolean allowsCredit(String tenantId, String workspaceId, String customerAccountId) {
                return creditTermDays(tenantId, workspaceId, customerAccountId).isPresent();
            }

            private OptionalInt creditTermDays(String tenantId, String workspaceId, String customerAccountId) {
                if (terms == null) return OptionalInt.empty();
                return terms.findTerms(tenantId, workspaceId, customerAccountId)
                        .filter(CustomerTermsQuery.CustomerTermsSnapshot::creditAllowed)
                        .map(snapshot -> OptionalInt.of(snapshot.dueDays()))
                        .orElseGet(OptionalInt::empty);
            }
        };
    }
}
