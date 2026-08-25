package com.salesmanager.test.payments;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.test.util.ReflectionTestUtils;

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
 * Business rule under test: an order can never be refunded, across any number
 * of separate refund calls, for more than the amount the customer actually
 * paid (the amount captured on the order's payment transaction).
 */
public class PaymentServiceRefundCapTest {

	private static final String MODULE_CODE = "moneyOrder";

	private PaymentServiceImpl paymentService;
	private TransactionService transactionService;
	private OrderService orderService;
	private PaymentModule paymentModule;

	private MerchantStore store;
	private Customer customer;
	private Order order;

	/** Transactions returned by transactionService.listTransactions(order), simulating the persisted ledger. */
	private final List<Transaction> ledger = new ArrayList<>();

	@Before
	public void setUp() throws Exception {
		transactionService = mock(TransactionService.class);
		orderService = mock(OrderService.class);
		paymentModule = mock(PaymentModule.class);

		PaymentServiceImpl real = new PaymentServiceImpl();
		ReflectionTestUtils.setField(real, "transactionService", transactionService);
		ReflectionTestUtils.setField(real, "orderService", orderService);

		Map<String, PaymentModule> modules = new HashMap<>();
		modules.put(MODULE_CODE, paymentModule);
		ReflectionTestUtils.setField(real, "paymentModules", modules);

		// spy so the store/module lookup plumbing (which reads encrypted merchant
		// configuration) can be stubbed out; the behaviour under test is the
		// refund amount cap, not module configuration lookup.
		paymentService = Mockito.spy(real);
		Map<String, IntegrationConfiguration> configuredModules = new HashMap<>();
		configuredModules.put(MODULE_CODE, new IntegrationConfiguration());
		doReturn(configuredModules).when(paymentService).getPaymentModulesConfigured(any());
		doReturn(new IntegrationModule()).when(paymentService).getPaymentMethodByCode(any(), any());

		store = new MerchantStore();
		customer = new Customer();

		order = new Order();
		order.setId(1L);
		order.setPaymentModuleCode(MODULE_CODE);
		order.setTotal(new BigDecimal("100.00"));
		OrderTotal totalLine = new OrderTotal();
		totalLine.setModule("total");
		totalLine.setValue(new BigDecimal("100.00"));
		order.getOrderTotal().add(totalLine);

		// The customer paid $100.00; this is the immutable, ground-truth captured amount.
		Transaction captured = new Transaction();
		captured.setId(10L);
		captured.setTransactionType(TransactionType.AUTHORIZECAPTURE);
		captured.setAmount(new BigDecimal("100.00"));
		when(transactionService.getRefundableTransaction(order)).thenReturn(captured);

		when(transactionService.listTransactions(order)).thenAnswer((InvocationOnMock inv) -> new ArrayList<>(ledger));

		// The fake payment gateway "succeeds" and returns a REFUND transaction with the requested amount.
		when(paymentModule.refund(any(Boolean.class), any(), any(), any(), any(BigDecimal.class), any(), any()))
				.thenAnswer((InvocationOnMock inv) -> {
					BigDecimal amt = inv.getArgument(4);
					Transaction refundTx = new Transaction();
					refundTx.setTransactionType(TransactionType.REFUND);
					refundTx.setAmount(amt);
					return refundTx;
				});
	}

	private void recordRefundInLedger(BigDecimal amount) {
		Transaction refundTx = new Transaction();
		refundTx.setTransactionType(TransactionType.REFUND);
		refundTx.setAmount(amount);
		ledger.add(refundTx);
	}

	@Test
	public void cumulativeRefundsExactlyEqualToAmountPaid_areAllAccepted() throws Exception {
		paymentService.processRefund(order, customer, store, new BigDecimal("60.00"));
		recordRefundInLedger(new BigDecimal("60.00"));

		Transaction second = paymentService.processRefund(order, customer, store, new BigDecimal("40.00"));

		assertEquals(new BigDecimal("40.00"), second.getAmount());
	}

	@Test
	public void secondRefund_thatWouldPushCumulativeTotalOverAmountPaid_isRejected() throws Exception {
		paymentService.processRefund(order, customer, store, new BigDecimal("60.00"));
		recordRefundInLedger(new BigDecimal("60.00"));

		try {
			paymentService.processRefund(order, customer, store, new BigDecimal("50.00"));
			fail("Expected a ServiceException: 60 already refunded + 50 requested > 100 paid");
		} catch (ServiceException expected) {
			assertTrue(expected.getMessageCode().contains("exceed"));
		}

		// the rejected refund must not have been persisted
		Mockito.verify(transactionService, Mockito.times(1)).create(any());
	}

	@Test
	public void singleRefund_greaterThanAmountPaid_isRejected() {
		try {
			paymentService.processRefund(order, customer, store, new BigDecimal("150.00"));
			fail("Expected a ServiceException: 150 requested > 100 paid");
		} catch (ServiceException expected) {
			assertTrue(expected.getMessageCode().contains("exceed"));
		}
	}

	/**
	 * Regression test for the original bug: the cap must be derived from the
	 * persisted transaction ledger (amount actually captured minus the sum of
	 * prior REFUND transactions), not from order.getTotal(). Here order.getTotal()
	 * is deliberately left at its original, un-decremented value (100.00) even
	 * though 60.00 has already been refunded according to the ledger -- simulating
	 * any drift between the mutable running total and the real refund history.
	 * The old implementation compared the new amount only against order.getTotal()
	 * and would have wrongly allowed this second refund (50 &lt; 100).
	 */
	@Test
	public void refundCap_isEnforcedFromLedger_evenWhenOrderTotalFieldIsStale() {
		recordRefundInLedger(new BigDecimal("60.00"));
		// order.getTotal() intentionally NOT decremented here (still 100.00)

		try {
			paymentService.processRefund(order, customer, store, new BigDecimal("50.00"));
			fail("Expected a ServiceException: 60 already refunded + 50 requested > 100 paid, "
					+ "regardless of what order.getTotal() currently reports");
		} catch (ServiceException expected) {
			assertTrue(expected.getMessageCode().contains("exceed"));
		}
	}

	@Test
	public void zeroOrNegativeRefundAmount_isRejected() {
		try {
			paymentService.processRefund(order, customer, store, BigDecimal.ZERO);
			fail("Expected a ServiceException for zero refund amount");
		} catch (ServiceException expected) {
			assertTrue(expected.getMessageCode().toLowerCase().contains("amount"));
		}

		try {
			paymentService.processRefund(order, customer, store, new BigDecimal("-10.00"));
			fail("Expected a ServiceException for negative refund amount");
		} catch (ServiceException expected) {
			assertTrue(expected.getMessageCode().toLowerCase().contains("amount"));
		}
	}
}
