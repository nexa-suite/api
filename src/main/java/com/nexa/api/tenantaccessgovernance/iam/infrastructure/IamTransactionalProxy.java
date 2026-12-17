package com.nexa.api.tenantaccessgovernance.iam.infrastructure;

import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.interceptor.MatchAlwaysTransactionAttributeSource;
import org.springframework.transaction.interceptor.NoRollbackRuleAttribute;
import org.springframework.transaction.interceptor.RuleBasedTransactionAttribute;
import org.springframework.transaction.interceptor.TransactionInterceptor;

/** Keeps IAM use case transaction demarcation in infrastructure. */
final class IamTransactionalProxy {
	private IamTransactionalProxy() { }

	@SafeVarargs
	static <T> T required(Object target, Class<T> contract, PlatformTransactionManager transactionManager,
			Class<? extends RuntimeException>... commitOn) {
		RuleBasedTransactionAttribute transaction = new RuleBasedTransactionAttribute();
		for (Class<? extends RuntimeException> expected : commitOn) {
			transaction.getRollbackRules().add(new NoRollbackRuleAttribute(expected));
		}
		MatchAlwaysTransactionAttributeSource attributes = new MatchAlwaysTransactionAttributeSource();
		attributes.setTransactionAttribute(transaction);
		ProxyFactory factory = new ProxyFactory(target);
		factory.setInterfaces(contract);
		factory.setProxyTargetClass(false);
		factory.addAdvice(new TransactionInterceptor(transactionManager, attributes));
		return contract.cast(factory.getProxy());
	}
}
