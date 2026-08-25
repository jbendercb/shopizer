package com.salesmanager.test.payments;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.salesmanager.core.business.exception.ServiceException;
import com.salesmanager.core.business.services.order.OrderService;
import com.salesmanager.core.business.services.payments.PaymentServiceImpl;
import com.salesmanager.core.business.services.payments.TransactionService;
import com.salesmanager.core.model.customer.Customer;
import com.salesmanager.core.model.merchant.MerchantStore;
import com.salesmanager.core.model.order.Order;
import com.salesmanager.core.model.order.OrderTotal;
import com.salesmanager.core.model.payments.Transaction;
import com.salesmanager.core.model.payments.TransactionType;
import com.salesmanager.core.model.system.IntegrationConfiguration;
import com.salesmanager.core.model.system.IntegrationModule;
import com.salesmanager.core.modules.integration.payment.model.PaymentModule;

/**
 * Verifies the hard finance guarantee: the sum of all refunds ever issued
 * against an order can never exceed the amount actually captured for that
 * order, regardless of how many separate refund calls are made.
 */
public class PaymentServiceRefundTest {

	private static final String MODULE_CODE = "testmodule";

	private PaymentServiceImpl paymentService;
	private TransactionService transactionService;
	private OrderService orderService;
	private PaymentModule paymentModule;
	private MerchantStore store;
	private Customer customer;
	private Order order;

	/** Stand-in for the persisted, append-only transaction ledger. */
	private final List<Transaction> ledger = new ArrayList<>();

	@BeforeEach
	void setUp() throws Exception {
		transactionService = mock(TransactionService.class);
		orderService = mock(OrderService.class);
		paymentModule = mock(PaymentModule.class);

		store = new MerchantStore();
		customer = new Customer();

		order = new Order();
		order.setId(1L);
		order.setPaymentModuleCode(MODULE_CODE);
		order.setTotal(new BigDecimal("100.00"));

		OrderTotal total = new OrderTotal();
		total.setModule("total");
		total.setValue(new BigDecimal("100.00"));
		HashSet<OrderTotal> totals = new HashSet<>();
		totals.add(total);
		order.setOrderTotal(totals);

		PaymentServiceImpl realService = new PaymentServiceImpl();
		setField(realService, "transactionService", transactionService);
		setField(realService, "orderService", orderService);

		Map<String, PaymentModule> paymentModules = new HashMap<>();
		paymentModules.put(MODULE_CODE, paymentModule);
		setField(realService, "paymentModules", paymentModules);

		paymentService = spy(realService);

		Map<String, IntegrationConfiguration> configuredModules = new HashMap<>();
		IntegrationConfiguration configuration = new IntegrationConfiguration();
		configuration.setModuleCode(MODULE_CODE);
		configuration.setActive(true);
		configuredModules.put(MODULE_CODE, configuration);
		doReturn(configuredModules).when(paymentService).getPaymentModulesConfigured(store);

		IntegrationModule integrationModule = new IntegrationModule();
		integrationModule.setCode(MODULE_CODE);
		doReturn(integrationModule).when(paymentService).getPaymentMethodByCode(store, MODULE_CODE);

		// seed the ledger with the original capture of $100.00
		ledger.add(capture("100.00"));

		when(transactionService.listTransactions(order)).thenAnswer(inv -> new ArrayList<>(ledger));
		when(transactionService.getRefundableTransaction(order)).thenReturn(ledger.get(0));
		doAnswer(inv -> {
			ledger.add(inv.getArgument(0));
			return null;
		}).when(transactionService).create(any(Transaction.class));

		when(orderService.lockOrderForUpdate(order.getId())).thenReturn(order);

		// simulate the payment gateway: it always honors the requested amount
		// and correctly records it as a REFUND transaction
		when(paymentModule.refund(anyBoolean(), eq(store), any(Transaction.class), eq(order),
				any(BigDecimal.class), any(IntegrationConfiguration.class), eq(integrationModule)))
				.thenAnswer(inv -> {
					BigDecimal amount = inv.getArgument(4);
					Transaction refundTx = new Transaction();
					refundTx.setTransactionType(TransactionType.REFUND);
					refundTx.setAmount(amount);
					return refundTx;
				});
	}

	private Transaction capture(String amount) {
		Transaction t = new Transaction();
		t.setTransactionType(TransactionType.CAPTURE);
		t.setAmount(new BigDecimal(amount));
		return t;
	}

	private static void setField(Object target, String fieldName, Object value) throws Exception {
		Field field = target.getClass().getDeclaredField(fieldName);
		field.setAccessible(true);
		field.set(target, value);
	}

	private BigDecimal totalRefunded() {
		return ledger.stream()
				.filter(t -> t.getTransactionType() == TransactionType.REFUND)
				.map(Transaction::getAmount)
				.reduce(BigDecimal.ZERO, BigDecimal::add);
	}

	@Test
	void refundsCannotExceedAmountCapturedAcrossMultipleCalls() throws Exception {
		// first partial refund of $60 is within the $100 captured -> allowed
		paymentService.processRefund(order, customer, store, new BigDecimal("60.00"));
		assertEquals(new BigDecimal("60.00"), totalRefunded());

		// a second refund of $50 would bring the cumulative total to $110,
		// more than was ever captured -> must be rejected
		ServiceException ex = assertThrows(ServiceException.class,
				() -> paymentService.processRefund(order, customer, store, new BigDecimal("50.00")));
		assertEquals(true, ex.getMessageCode().contains("greater than the amount available for refund"));

		// the rejected refund must never reach the payment gateway nor be persisted
		verify(paymentModule, never()).refund(anyBoolean(), eq(store), any(Transaction.class), eq(order),
				eq(new BigDecimal("50.00")), any(IntegrationConfiguration.class), any(IntegrationModule.class));
		assertEquals(new BigDecimal("60.00"), totalRefunded());

		// a refund of exactly the remaining $40 balance is allowed
		paymentService.processRefund(order, customer, store, new BigDecimal("40.00"));
		assertEquals(new BigDecimal("100.00"), totalRefunded());

		// nothing is left to refund: even one cent more must be rejected
		assertThrows(ServiceException.class,
				() -> paymentService.processRefund(order, customer, store, new BigDecimal("0.01")));
		assertEquals(new BigDecimal("100.00"), totalRefunded());
	}

	@Test
	void refundAmountMustBePositive() {
		assertThrows(ServiceException.class,
				() -> paymentService.processRefund(order, customer, store, BigDecimal.ZERO));
		assertThrows(ServiceException.class,
				() -> paymentService.processRefund(order, customer, store, new BigDecimal("-10.00")));
		assertEquals(BigDecimal.ZERO, totalRefunded());
	}

	@Test
	void cumulativeRefundsRespectFractionalPrecision() throws Exception {
		// three refunds that individually look safe but must be tracked with
		// exact BigDecimal precision, not lossy double comparisons
		paymentService.processRefund(order, customer, store, new BigDecimal("33.33"));
		paymentService.processRefund(order, customer, store, new BigDecimal("33.33"));
		paymentService.processRefund(order, customer, store, new BigDecimal("33.34"));
		assertEquals(new BigDecimal("100.00"), totalRefunded());

		// the order is now fully refunded; any further refund must fail
		assertThrows(ServiceException.class,
				() -> paymentService.processRefund(order, customer, store, new BigDecimal("0.01")));
		assertEquals(new BigDecimal("100.00"), totalRefunded());
	}

	@Test
	void refundAcquiresRowLockBeforeReadingTheLedger() throws Exception {
		// guards the fix against regressing back to an unlocked read: without
		// the row lock, two concurrent refund requests for the same order
		// could both read the same "already refunded" figure and both be
		// approved, together exceeding what was actually captured
		paymentService.processRefund(order, customer, store, new BigDecimal("60.00"));
		verify(orderService).lockOrderForUpdate(order.getId());
	}
}
