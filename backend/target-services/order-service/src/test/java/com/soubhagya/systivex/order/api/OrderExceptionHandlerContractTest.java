package com.soubhagya.systivex.order.api;

import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.soubhagya.systivex.order.CheckoutService;
import com.soubhagya.systivex.order.IdempotentCheckoutService;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

/** HTTP contract of every response body produced by OrderExceptionHandler. */
class OrderExceptionHandlerContractTest {

    private static final String VALID_REQUEST =
            """
            {"productId":"SKU-1001","quantity":1,"customerId":"CUST-1001","amount":1499.00}
            """;
    private static final String IDEMPOTENCY_KEY = "client-key-must-never-be-echoed-42";
    private static final UUID ORDER_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");

    private CheckoutService checkoutService;
    private IdempotentCheckoutService idempotentCheckoutService;
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        checkoutService = mock(CheckoutService.class);
        idempotentCheckoutService = mock(IdempotentCheckoutService.class);
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new OrderController(checkoutService, idempotentCheckoutService))
                        .setValidator(validator)
                        .setControllerAdvice(new OrderExceptionHandler())
                        .build();
    }

    private ResultActions post(String body) throws Exception {
        return mvc.perform(
                MockMvcRequestBuilders.post("/api/v1/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body));
    }

    private ResultActions postWithKey(String body) throws Exception {
        return mvc.perform(
                MockMvcRequestBuilders.post("/api/v1/orders")
                        .header("Idempotency-Key", IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body));
    }

    private void keyedCheckoutFailsWith(RuntimeException failure) {
        when(idempotentCheckoutService.checkout(anyString(), any(OrderRequest.class)))
                .thenThrow(failure);
    }

    private void unkeyedCheckoutFailsWith(RuntimeException failure) {
        when(checkoutService.checkout(any(UUID.class), any(OrderRequest.class))).thenThrow(failure);
    }

    private static OrderRequest request() {
        return new OrderRequest("SKU-1001", 1, "CUST-1001", new BigDecimal("1499.00"));
    }

    @Test
    void validationFailureUsesValidationEnvelope() throws Exception {
        post(
                        """
                        {"productId":"","quantity":0,"customerId":"","amount":null}
                        """)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$", aMapWithSize(5)))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(jsonPath("$.message").value("Request validation failed"))
                .andExpect(jsonPath("$.path").value("/api/v1/orders"))
                .andExpect(jsonPath("$.fieldErrors", aMapWithSize(4)))
                .andExpect(jsonPath("$.fieldErrors", hasKey("productId")))
                .andExpect(jsonPath("$.fieldErrors", hasKey("quantity")))
                .andExpect(jsonPath("$.fieldErrors", hasKey("customerId")))
                .andExpect(jsonPath("$.fieldErrors", hasKey("amount")))
                .andExpect(content().string(not(containsString("stackTrace"))));
    }

    @Test
    void idempotencyKeyReusedConflictUsesItsOwnReason() throws Exception {
        keyedCheckoutFailsWith(
                new IdempotencyConflictException(
                        IdempotencyConflictException.REASON_KEY_REUSED,
                        "Idempotency-Key was already used with a different request payload"));

        postWithKey(VALID_REQUEST)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$", aMapWithSize(5)))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.error").value("Conflict"))
                .andExpect(
                        jsonPath("$.message")
                                .value(
                                        "Idempotency-Key was already used with a different request payload"))
                .andExpect(jsonPath("$.path").value("/api/v1/orders"))
                .andExpect(jsonPath("$.reason").value("IDEMPOTENCY_KEY_CONFLICT"))
                .andExpect(jsonPath("$.fieldErrors").doesNotExist())
                .andExpect(content().string(not(containsString(IDEMPOTENCY_KEY))));
    }

    @Test
    void idempotencyKeyInProgressConflictUsesItsOwnReason() throws Exception {
        keyedCheckoutFailsWith(
                new IdempotencyConflictException(
                        IdempotencyConflictException.REASON_IN_PROGRESS,
                        "A checkout for this Idempotency-Key is already in progress"));

        postWithKey(VALID_REQUEST)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$", aMapWithSize(5)))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.error").value("Conflict"))
                .andExpect(
                        jsonPath("$.message")
                                .value("A checkout for this Idempotency-Key is already in progress"))
                .andExpect(jsonPath("$.path").value("/api/v1/orders"))
                .andExpect(jsonPath("$.reason").value("IDEMPOTENCY_KEY_IN_PROGRESS"))
                .andExpect(jsonPath("$.fieldErrors").doesNotExist())
                .andExpect(content().string(not(containsString(IDEMPOTENCY_KEY))));
    }

    @Test
    void invalidIdempotencyKeyUsesBadRequestEnvelopeWithoutEchoingKey() throws Exception {
        keyedCheckoutFailsWith(
                new InvalidIdempotencyKeyException(
                        "Idempotency-Key header must not contain control characters"));

        postWithKey(VALID_REQUEST)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$", aMapWithSize(4)))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(
                        jsonPath("$.message")
                                .value("Idempotency-Key header must not contain control characters"))
                .andExpect(jsonPath("$.path").value("/api/v1/orders"))
                .andExpect(jsonPath("$.reason").doesNotExist())
                .andExpect(jsonPath("$.fieldErrors").doesNotExist())
                .andExpect(content().string(not(containsString(IDEMPOTENCY_KEY))));
    }

    @Test
    void checkoutStateUnavailableUsesServiceUnavailableEnvelope() throws Exception {
        keyedCheckoutFailsWith(
                new CheckoutStateUnavailableException(
                        "Stored checkout state could not be reproduced; checkout cannot be replayed"));

        postWithKey(VALID_REQUEST)
                .andExpect(status().is(503))
                .andExpect(jsonPath("$", aMapWithSize(4)))
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.error").value("Service Unavailable"))
                .andExpect(
                        jsonPath("$.message")
                                .value(
                                        "Stored checkout state could not be reproduced; checkout cannot be replayed"))
                .andExpect(jsonPath("$.path").value("/api/v1/orders"))
                .andExpect(jsonPath("$.reason").doesNotExist())
                .andExpect(jsonPath("$.fieldErrors").doesNotExist());
    }

    @Test
    void inventoryRejectionUsesFailedOrderBody() throws Exception {
        unkeyedCheckoutFailsWith(
                new InventoryRejectedException(
                        ORDER_ID, request(), "Inventory reservation rejected for product SKU-1001"));

        post(VALID_REQUEST)
                .andExpect(status().is(422))
                .andExpect(jsonPath("$", aMapWithSize(9)))
                .andExpect(jsonPath("$.orderId").value(ORDER_ID.toString()))
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.reason").value("INVENTORY_REJECTED"))
                .andExpect(
                        jsonPath("$.message")
                                .value("Inventory reservation rejected for product SKU-1001"))
                .andExpect(jsonPath("$.reservationId").value(nullValue()))
                .andExpect(jsonPath("$.authorizationId").value(nullValue()))
                .andExpect(jsonPath("$.productId").value("SKU-1001"))
                .andExpect(jsonPath("$.quantity").value(1))
                .andExpect(jsonPath("$.amount").value(1499.00))
                .andExpect(jsonPath("$.error").doesNotExist())
                .andExpect(jsonPath("$.path").doesNotExist())
                .andExpect(jsonPath("$.fieldErrors").doesNotExist())
                .andExpect(content().string(not(containsString("InventoryRejectedException"))))
                .andExpect(content().string(not(containsString("stackTrace"))));
    }

    @Test
    void paymentDeclineUsesFailedOrderBody() throws Exception {
        unkeyedCheckoutFailsWith(
                new PaymentDeclinedException(
                        ORDER_ID, request(), "Payment authorization declined for customer CUST-1001"));

        post(VALID_REQUEST)
                .andExpect(status().is(422))
                .andExpect(jsonPath("$", aMapWithSize(9)))
                .andExpect(jsonPath("$.orderId").value(ORDER_ID.toString()))
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.reason").value("PAYMENT_DECLINED"))
                .andExpect(
                        jsonPath("$.message")
                                .value("Payment authorization declined for customer CUST-1001"))
                .andExpect(jsonPath("$.reservationId").value(nullValue()))
                .andExpect(jsonPath("$.authorizationId").value(nullValue()))
                .andExpect(jsonPath("$.productId").value("SKU-1001"))
                .andExpect(jsonPath("$.quantity").value(1))
                .andExpect(jsonPath("$.amount").value(1499.00))
                .andExpect(jsonPath("$.error").doesNotExist())
                .andExpect(jsonPath("$.path").doesNotExist())
                .andExpect(jsonPath("$.fieldErrors").doesNotExist())
                .andExpect(content().string(not(containsString("PaymentDeclinedException"))))
                .andExpect(content().string(not(containsString("stackTrace"))));
    }

    @Test
    void downstreamUnavailableUsesFailedOrderBody() throws Exception {
        unkeyedCheckoutFailsWith(
                new DownstreamUnavailableException(
                        ORDER_ID,
                        request(),
                        "Payment service unavailable; checkout cannot complete"));

        post(VALID_REQUEST)
                .andExpect(status().is(503))
                .andExpect(jsonPath("$", aMapWithSize(9)))
                .andExpect(jsonPath("$.orderId").value(ORDER_ID.toString()))
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.reason").value("DOWNSTREAM_UNAVAILABLE"))
                .andExpect(
                        jsonPath("$.message")
                                .value("Payment service unavailable; checkout cannot complete"))
                .andExpect(jsonPath("$.reservationId").value(nullValue()))
                .andExpect(jsonPath("$.authorizationId").value(nullValue()))
                .andExpect(jsonPath("$.error").doesNotExist())
                .andExpect(jsonPath("$.path").doesNotExist())
                .andExpect(jsonPath("$.fieldErrors").doesNotExist())
                .andExpect(content().string(not(containsString("DownstreamUnavailableException"))));
    }

    @Test
    void databaseFailureUsesServiceUnavailableEnvelopeWithoutSqlInternals() throws Exception {
        unkeyedCheckoutFailsWith(
                new DataRetrievalFailureException(
                        "jdbc:postgresql://secret-order-host/order_db user=order_app SQL: SELECT * FROM orders"));

        post(VALID_REQUEST)
                .andExpect(status().is(503))
                .andExpect(jsonPath("$", aMapWithSize(4)))
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.error").value("Service Unavailable"))
                .andExpect(
                        jsonPath("$.message")
                                .value("Order storage unavailable; checkout cannot complete"))
                .andExpect(jsonPath("$.path").value("/api/v1/orders"))
                .andExpect(jsonPath("$.reason").doesNotExist())
                .andExpect(jsonPath("$.fieldErrors").doesNotExist())
                .andExpect(content().string(not(containsString("secret-order-host"))))
                .andExpect(content().string(not(containsString("SELECT * FROM orders"))))
                .andExpect(content().string(not(containsString("DataRetrievalFailureException"))));
    }
}
