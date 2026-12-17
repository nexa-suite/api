package com.nexa.api.tenantaccessgovernance.tenantmanagement.infrastructure;

import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.in.OrganizationAdministrationUseCase;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.out.OrganizationAdministrationPort;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.service.OrganizationAdministrationService;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.service.BuyerMembershipDirectoryService;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.service.ActiveSalesMembershipDirectoryService;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.BuyerMembershipDirectory;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.ActiveSalesMembershipDirectory;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.out.RoleDefinitionPersistencePort;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.out.AuthorizationVersionPort;
import com.nexa.api.tenantaccessgovernance.iam.application.port.out.SecurityAuditPort;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.in.SalesSupervisionDirectory;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.in.SalesSupervisionUseCase;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.out.SalesSupervisionStore;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.service.SalesSupervisionAccessService;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.service.SalesSupervisionService;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
@Profile("!test")
public class OrganizationAdministrationRuntimeConfiguration {
    @Bean
    SalesSupervisionDirectory salesSupervisionDirectory(SalesSupervisionStore store) {
        return new SalesSupervisionAccessService(store);
    }

    @Bean
    SalesSupervisionUseCase salesSupervisionUseCase(SalesSupervisionStore store, SecurityAuditPort audit,
            Clock clock, PlatformTransactionManager transactionManager) {
        return TenantTransactionalProxy.required(new SalesSupervisionService(store, audit, clock),
                SalesSupervisionUseCase.class, transactionManager);
    }

	@Bean
	BuyerMembershipDirectory buyerMembershipDirectory(OrganizationAdministrationPort port) {
		return new BuyerMembershipDirectoryService(port);
	}

	@Bean
	ActiveSalesMembershipDirectory activeSalesMembershipDirectory(OrganizationAdministrationPort port) {
		return new ActiveSalesMembershipDirectoryService(port);
	}

	@Bean
	OrganizationAdministrationUseCase organizationAdministrationUseCase(OrganizationAdministrationPort port,
			com.nexa.api.tenantaccessgovernance.iam.application.port.out.SecurityAuditPort audit,
			com.nexa.api.shared.application.port.out.ChangeEventPersistencePort changes,
			RoleDefinitionPersistencePort roleDefinitions, AuthorizationVersionPort authorizationVersions,
			PlatformTransactionManager transactionManager) {
		return TenantTransactionalProxy.required(new OrganizationAdministrationService(port, audit, changes, roleDefinitions, authorizationVersions),
				OrganizationAdministrationUseCase.class, transactionManager);
	}
}
