package com.nexa.api.bootstrap.runtime.boundaries;

import com.nexa.api.salescommitment.application.directorder.port.DirectOrderUseCase;
import com.nexa.api.salescommitment.application.port.PurchaseRequestDraftPort;
import com.nexa.api.salescommitment.application.purchaserequest.port.FieldPurchaseRequestSubmissionUseCase;
import com.nexa.api.salescommitment.application.purchaserequest.port.PurchaseRequestUseCase;
import com.nexa.api.salescommitment.application.salesorder.export.port.SalesOrderSummaryExportUseCase;
import com.nexa.api.salescommitment.application.salesorder.port.ManualSalesOrderDraftUseCase;
import com.nexa.api.salescommitment.application.salesorder.port.ManualSalesOrderUseCase;
import com.nexa.api.salescommitment.application.salesorder.port.SalesOrderUseCase;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static com.nexa.api.bootstrap.runtime.boundaries.CentralTenantUseCaseFallbackGuardConfigurationTests.assertBlocked;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class CentralSalesFallbackGuardConfigurationTests {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(CentralSalesFallbackGuardConfiguration.class,
                    CentralTenantBusinessDataAccessGuardConfiguration.class, CentralSalesDelegates.class);

    @ParameterizedTest
    @ValueSource(strings = {"default", "local", "tenant-cloud"})
    void disabledSalesRoutesBlockEveryTenantEntrypointBeforeCentralPersistence(String profile) {
        contextRunner.withPropertyValues("spring.profiles.active=" + profile).run(context -> {
            assertThat(context).hasNotFailed();
            assertBlocked(context.getBean(PurchaseRequestDraftPort.class), context.getBean("purchaseRequestDraftService"));
            assertBlocked(context.getBean(PurchaseRequestUseCase.class), context.getBean("purchaseRequestUseCase"));
            assertBlocked(context.getBean(FieldPurchaseRequestSubmissionUseCase.class), context.getBean("fieldPurchaseRequestSubmissionService"));
            assertBlocked(context.getBean(SalesOrderUseCase.class), context.getBean("salesOrderUseCase"));
            assertBlocked(context.getBean(DirectOrderUseCase.class), context.getBean("directOrderUseCase"));
            assertBlocked(context.getBean(ManualSalesOrderUseCase.class), context.getBean("manualSalesOrderUseCase"));
            assertBlocked(context.getBean(ManualSalesOrderDraftUseCase.class), context.getBean("manualSalesOrderDraftUseCase"));
            assertBlocked(context.getBean(SalesOrderSummaryExportUseCase.class), context.getBean("salesOrderSummaryExportUseCase"));
        });
    }

    @Configuration(proxyBeanMethods = false)
    static class CentralSalesDelegates {
        @Bean(name = "purchaseRequestDraftService")
        PurchaseRequestDraftPort purchaseRequestDraftService() {
            return mock(PurchaseRequestDraftPort.class);
        }

        @Bean(name = "purchaseRequestUseCase")
        PurchaseRequestUseCase purchaseRequestUseCase() {
            return mock(PurchaseRequestUseCase.class);
        }

        @Bean(name = "fieldPurchaseRequestSubmissionService")
        FieldPurchaseRequestSubmissionUseCase fieldPurchaseRequestSubmissionService() {
            return mock(FieldPurchaseRequestSubmissionUseCase.class);
        }

        @Bean(name = "salesOrderUseCase")
        SalesOrderUseCase salesOrderUseCase() {
            return mock(SalesOrderUseCase.class);
        }

        @Bean(name = "directOrderUseCase")
        DirectOrderUseCase directOrderUseCase() {
            return mock(DirectOrderUseCase.class);
        }

        @Bean(name = "manualSalesOrderUseCase")
        ManualSalesOrderUseCase manualSalesOrderUseCase() {
            return mock(ManualSalesOrderUseCase.class);
        }

        @Bean(name = "manualSalesOrderDraftUseCase")
        ManualSalesOrderDraftUseCase manualSalesOrderDraftUseCase() {
            return mock(ManualSalesOrderDraftUseCase.class);
        }

        @Bean(name = "salesOrderSummaryExportUseCase")
        SalesOrderSummaryExportUseCase salesOrderSummaryExportUseCase() {
            return mock(SalesOrderSummaryExportUseCase.class);
        }
    }
}
