package com.nexa.api.bootstrap.runtime.boundaries;

import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseRouter;
import com.nexa.api.shared.application.error.TenantBusinessDatabaseUnavailableException;
import com.nexa.api.businesstraceability.application.publicapi.BusinessTraceabilityCommands;
import com.nexa.api.creditreceivables.application.exception.CreditAccountConfigurationUnavailableException;
import com.nexa.api.creditreceivables.application.exception.CreditReceivableOperationException;
import com.nexa.api.creditreceivables.application.publicapi.CreditAccountConfigurationUseCase;
import com.nexa.api.creditreceivables.application.publicapi.CreditAccountConfigurationAuthorization;
import com.nexa.api.creditreceivables.application.publicapi.CreditAccountConfigurationCommands;
import com.nexa.api.creditreceivables.application.publicapi.CreditAccountConfigurationQuery;
import com.nexa.api.creditreceivables.tenantdatabase.TenantCreditAccountAdapterFactory;
import com.nexa.api.customerbuyerrelationships.application.publicapi.CustomerAccountDirectoryQuery;
import com.nexa.api.customerbuyerrelationships.tenantdatabase.TenantCustomerAccountDirectoryQueryFactory;
import com.nexa.api.shared.context.RlsRequestScope;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.in.SalesSupervisionDirectory;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.MembershipRole;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.List;
import java.util.UUID;

/** Executes BC-07 setup against only the verified Tenant callback transaction. */
public final class TenantBoundCreditAccountConfigurationUseCase implements CreditAccountConfigurationUseCase {
    private final TenantBusinessDatabaseRouter router;
    private final TenantCustomerAccountDirectoryQueryFactory accountDirectory;
    private final TenantCreditAccountAdapterFactory creditAdapters;
    private final TenantBusinessTraceabilityBindingsFactory traceabilityBindings;
    private final SalesSupervisionDirectory supervision;

    public TenantBoundCreditAccountConfigurationUseCase(TenantBusinessDatabaseRouter router,
            TenantCustomerAccountDirectoryQueryFactory accountDirectory,
            TenantCreditAccountAdapterFactory creditAdapters,
            TenantBusinessTraceabilityBindingsFactory traceabilityBindings, SalesSupervisionDirectory supervision) {
        this.router = Objects.requireNonNull(router, "Tenant business database router is required");
        this.accountDirectory = Objects.requireNonNull(accountDirectory,
                "Tenant Customer Account directory factory is required");
        this.creditAdapters = Objects.requireNonNull(creditAdapters,
                "Tenant Credit & Receivables adapter factory is required");
        this.traceabilityBindings = Objects.requireNonNull(traceabilityBindings,
                "Tenant traceability bindings factory is required");
        this.supervision = Objects.requireNonNull(supervision);
    }

    @Override
    public CustomerAccountDirectoryQuery.Page candidates(CurrentAccessContext context, String search,
            String status, int page, int size) {
        requireScope(context);
        try {
            var owners = scopedSalesOwners(context);
            UUID tenant = context.tenantId().value(), workspace = context.workspaceId().value();
            return router.inTransaction(context, jdbc -> owners.isPresent()
                    ? directory(jdbc).listForSalesOwners(tenant, workspace, owners.get(), search, status, page, size)
                    : directory(jdbc).list(tenant, workspace, Optional.empty(), search, status, page, size));
        } catch (TenantBusinessDatabaseUnavailableException | DataAccessException exception) {
            throw new CreditAccountConfigurationUnavailableException(exception);
        }
    }

    @Override
    public CreditAccountConfigurationQuery.Snapshot find(CurrentAccessContext context, UUID customerAccountId,
            String currency) {
        requireScope(context);
        Objects.requireNonNull(customerAccountId, "Client Account id is required");
        try {
            var owners = scopedSalesOwners(context);
            return router.inTransaction(context, jdbc -> {
                requireCustomerAccount(context, customerAccountId, jdbc, owners);
                ConfigurationBindings bindings = configurationBindings(jdbc);
                return bindings.query().find(context.tenantId().value(), context.workspaceId().value(),
                        customerAccountId, currency);
            });
        } catch (TenantBusinessDatabaseUnavailableException | DataAccessException exception) {
            throw new CreditAccountConfigurationUnavailableException(exception);
        }
    }

    @Override
    public CreditAccountConfigurationQuery.Snapshot configure(CurrentAccessContext context, UUID customerAccountId,
            String currency, BigDecimal creditLimit, boolean active, boolean createIfAbsent, Long expectedVersion,
            String idempotencyKey, String requestHash, Instant now) {
        requireScope(context);
        Objects.requireNonNull(customerAccountId, "Client Account id is required");
        try {
            var owners = scopedSalesOwners(context);
            return router.inTransaction(context, jdbc -> {
                requireCustomerAccount(context, customerAccountId, jdbc, owners);
                ConfigurationBindings bindings = configurationBindings(jdbc);
                CreditAccountConfigurationCommands.Request command = new CreditAccountConfigurationCommands.Request(
                        context.tenantId().value(), context.workspaceId().value(), customerAccountId,
                        context.membershipId().value(), currency, creditLimit, active, createIfAbsent,
                        expectedVersion, idempotencyKey, requestHash, now);
                return bindings.commands().configure(command);
            });
        } catch (TenantBusinessDatabaseUnavailableException | DataAccessException exception) {
            throw new CreditAccountConfigurationUnavailableException(exception);
        }
    }

    private ConfigurationBindings configurationBindings(JdbcTemplate jdbc) {
        TenantBusinessTraceabilityBindingsFactory.Bindings traceability = traceabilityBindings.bindTo(jdbc);
        TenantCreditAccountAdapterFactory.ConfigurationBindings credit = creditAdapters.bindConfigurationTo(
                jdbc, traceability.commands());
        return new ConfigurationBindings(credit.query(), credit.commands());
    }

    private CustomerAccountDirectoryQuery directory(JdbcTemplate jdbc) {
        return Objects.requireNonNull(accountDirectory.bindTo(jdbc),
                "Tenant Customer Account directory factory returned no query");
    }

    private void requireCustomerAccount(CurrentAccessContext context, UUID customerAccountId, JdbcTemplate jdbc,
            Optional<List<UUID>> owners) {
        CustomerAccountDirectoryQuery accounts = directory(jdbc);
        UUID tenantId = context.tenantId().value();
        UUID workspaceId = context.workspaceId().value();
        Optional<CustomerAccountDirectoryQuery.Entry> account = owners
                .map(owner -> accounts.lockAssigned(tenantId, workspaceId, customerAccountId, owner))
                .orElseGet(() -> accounts.find(tenantId, workspaceId, customerAccountId));
        if (account.isEmpty()) {
            throw new CreditReceivableOperationException("CLIENT_ACCOUNT_NOT_FOUND");
        }
    }

    private Optional<List<UUID>> scopedSalesOwners(CurrentAccessContext context) {
        if (context.hasRole(MembershipRole.COMPANY_OWNER)) return Optional.empty();
        if (context.hasRole(MembershipRole.BUSINESS_OPERATIONS_MANAGER)) {
            return Optional.of(supervision.activeSalesIds(context).stream().map(UUID::fromString).toList());
        }
        return Optional.of(List.of(context.membershipId().value()));
    }

    private static void requireScope(CurrentAccessContext context) {
        CreditAccountConfigurationAuthorization.require(context);
        UUID tenantId = context.tenantId().value();
        UUID workspaceId = context.workspaceId().value();
        RlsRequestScope.Scope current = RlsRequestScope.current();
        if (current == null || !tenantId.equals(current.tenantId()) || !workspaceId.equals(current.workspaceId())) {
            throw new com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.AccessPolicyViolation(
                    "Credit configuration requires the matching verified Tenant and Workspace scope");
        }
    }

    private record ConfigurationBindings(CreditAccountConfigurationQuery query,
                                         CreditAccountConfigurationCommands commands) { }
}
