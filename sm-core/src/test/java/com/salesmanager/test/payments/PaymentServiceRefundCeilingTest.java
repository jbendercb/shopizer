package com.salesmanager.test.payments;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.salesmanager.core.business.exception.ServiceException;
import com.salesmanager.core.business.services.order.OrderService;
import com.salesmanager.core.business.services.payments.PaymentServiceImpl;
import com.salesmanager.core.business.services.payments.TransactionService;
import com.salesmanager.core.model.customer.Customer;
import com.salesmanager.core.model.merchant.MerchantStore;
import com.salesmanager.core.model.order.Order;
import com.salesmanager.core.model.payments.Transaction;
import com.salesmanager.core.model.payments.TransactionType;
import com.salesmanager.core.model.system.IntegrationConfiguration;
import com.salesmanager.core.modules.integration.payment.model.PaymentModule;

/**
 * Verifies the business obligation: an order can never be refunded for more than
 * the customer actually paid, no matter how many separate refund calls are issued
 * against it. This is tested against {@link PaymentServiceImpl#processRefund}
 * directly, driving the same ledger (persisted transactions) that the real system
 * uses, rather than asserting anything about method shapes.
 */
public class PaymentServiceRefundCeilingTest {

	private static final String MODULE_CODE = "moduleCode";

	private PaymentServiceImpl paymentService;
	private TransactionService transactionService;
	private OrderService orderService;
	private PaymentModule paymentModule;

	// simulates the persisted transaction ledger for the order
	private final List<Transaction> ledger = new ArrayList<Transaction>();

	@Before
	public void setUp() throws Exception {
		transactionService = mock(TransactionService.class);
		orderService = mock(OrderService.class);
		paymentModule = mock(PaymentModule.class);

		PaymentServiceImpl real = new PaymentServiceImpl();
		ReflectionTestUtils.setField(real, "transactionService", transactionService);
		ReflectionTestUtils.setField(real, "orderService", orderService);

		Map<String, PaymentModule> paymentModules = new HashMap<String, PaymentModule>();
		paymentModules.put(MODULE_CODE, paymentModule);
		ReflectionTestUtils.setField(real, "paymentModules", paymentModules);

		paymentService = spy(real);

		// bypass merchant configuration / encryption resolution - not the concern of this test
		IntegrationConfiguration configuration = new IntegrationConfiguration();
		configuration.setModuleCode(MODULE_CODE);
		Map<String, IntegrationConfiguration> configuredModules = new HashMap<String, IntegrationConfiguration>();
		configuredModules.put(MODULE_CODE, configuration);
		doReturn(configuredModules).when(paymentService).getPaymentModulesConfigured(any(MerchantStore.class));
		doReturn(null).when(paymentService).getPaymentMethodByCode(any(MerchantStore.class), any(String.class));

		// the base captured/paid transaction never changes across refund calls
		Transaction capture = new Transaction();
		capture.setTransactionType(TransactionType.AUTHORIZECAPTURE);
		capture.setAmount(new BigDecimal("100.00"));
		capture.setTransactionDate(new Date());
		ledger.add(capture);

		when(transactionService.getRefundableTransaction(any(Order.class))).thenReturn(capture);
		when(transactionService.listTransactions(any(Order.class))).thenAnswer(inv -> new ArrayList<>(ledger));

		// simulate persistence: creating a transaction makes it visible in the ledger for subsequent calls
		doAnswer(invocation -> {
			Transaction t = invocation.getArgument(0);
			ledger.add(t);
			return null;
		}).when(transactionService).create(any(Transaction.class));

		// simulate the payment gateway building a refund transaction for the requested amount
		when(paymentModule.refund(anyBoolean(), any(MerchantStore.class), any(Transaction.class), any(Order.class),
				any(BigDecimal.class), any(IntegrationConfiguration.class), any())).thenAnswer(inv -> {
					Transaction refund = new Transaction();
					refund.setTransactionType(TransactionType.REFUND);
					refund.setAmount(inv.getArgument(4));
					refund.setTransactionDate(new Date());
					return refund;
				});
	}

	private Order newOrder(BigDecimal total) {
		Order order = new Order();
		order.setId(1L);
		order.setPaymentModuleCode(MODULE_CODE);
		order.setTotal(total);
		return order;
	}

	@Test
	public void cumulativeRefundsCannotExceedAmountPaid() throws Exception {
		Order order = newOrder(new BigDecimal("100.00"));
		Customer customer = new Customer();
		MerchantStore store = new MerchantStore();

		// first partial refund: well within the captured 100.00
		Transaction first = paymentService.processRefund(order, customer, store, new BigDecimal("60.00"));
		assertEquals(new BigDecimal("60.00"), first.getAmount());

		// second refund that would bring cumulative refunds to 101.00 must be rejected,
		// even though nothing here checks the (separately mutated) Order.total field
		try {
			paymentService.processRefund(order, customer, store, new BigDecimal("41.00"));
			fail("Expected refund exceeding the amount actually paid to be rejected");
		} catch (ServiceException expected) {
			assertTrue(expected.getMessageCode().contains("greater than the total allowed"));
		}

		// a refund that exactly exhausts the remaining captured balance (40.00) must succeed
		Transaction second = paymentService.processRefund(order, customer, store, new BigDecimal("40.00"));
		assertEquals(new BigDecimal("40.00"), second.getAmount());

		// order is now fully refunded (60 + 40 == 100 captured); any further refund must be rejected
		try {
			paymentService.processRefund(order, customer, store, new BigDecimal("0.01"));
			fail("Expected refund on a fully-refunded order to be rejected");
		} catch (ServiceException expected) {
			assertTrue(expected.getMessageCode().contains("greater than the total allowed"));
		}
	}

	@Test
	public void refundGuardIsIndependentOfMutableOrderTotal() throws Exception {
		// Order.total is set to a stale/incorrect value that would (wrongly) allow the
		// second refund if the check trusted Order.total instead of the transaction ledger.
		Order order = newOrder(new BigDecimal("999999.00"));
		Customer customer = new Customer();
		MerchantStore store = new MerchantStore();

		paymentService.processRefund(order, customer, store, new BigDecimal("100.00"));

		try {
			paymentService.processRefund(order, customer, store, new BigDecimal("1.00"));
			fail("Expected refund ceiling to be enforced from captured/refunded transaction history, "
					+ "not from the mutable Order.total field");
		} catch (ServiceException expected) {
			assertTrue(expected.getMessageCode().contains("greater than the total allowed"));
		}
	}

	@Test
	public void zeroOrNegativeRefundAmountIsRejected() {
		Order order = newOrder(new BigDecimal("100.00"));
		Customer customer = new Customer();
		MerchantStore store = new MerchantStore();

		try {
			paymentService.processRefund(order, customer, store, BigDecimal.ZERO);
			fail("Expected zero refund amount to be rejected");
		} catch (ServiceException expected) {
			assertTrue(expected.getMessageCode().toLowerCase().contains("greater than zero"));
		}

		try {
			paymentService.processRefund(order, customer, store, new BigDecimal("-10.00"));
			fail("Expected negative refund amount to be rejected");
		} catch (ServiceException expected) {
			assertTrue(expected.getMessageCode().toLowerCase().contains("greater than zero"));
		}
	}
}
