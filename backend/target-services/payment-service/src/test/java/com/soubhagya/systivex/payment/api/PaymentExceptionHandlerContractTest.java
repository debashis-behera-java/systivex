package com.soubhagya.systivex.payment.api;

import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.soubhagya.systivex.payment.PaymentAuthorizationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

/** HTTP contract of PaymentExceptionHandler: five keys for 400, three for 422/503. */
class PaymentExceptionHandlerContractTest {

    private PaymentAuthorizationService authorizations;
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        authorizations = mock(PaymentAuthorizationService.class);
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        mvc =
                MockMvcBuilders.standaloneSetup(new PaymentController(authorizations))
                        .setValidator(validator)
                        .setControllerAdvice(new PaymentExceptionHandler())
                        .build();
    }

    private ResultActions post(String body) throws Exception {
        return mvc.perform(
                MockMvcRequestBuilders.post("/internal/v1/payments/authorize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body));
    }

    private void authorizationFailsWith(RuntimeException failure) {
        when(authorizations.authorize(any(AuthorizeRequest.class))).thenThrow(failure);
    }

    @Test
    void validationFailureUsesValidationEnvelope() throws Exception {
        post(
                        """
                        {"customerId":"","amount":null}
                        """)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$", aMapWithSize(5)))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(jsonPath("$.message").value("Request validation failed"))
                .andExpect(jsonPath("$.path").value("/internal/v1/payments/authorize"))
                .andExpect(jsonPath("$.fieldErrors", aMapWithSize(2)))
                .andExpect(jsonPath("$.fieldErrors", hasKey("customerId")))
                .andExpect(jsonPath("$.fieldErrors", hasKey("amount")))
                .andExpect(content().string(not(containsString("stackTrace"))));
    }

    @Test
    void authorizationDeclineUsesThreeKeyUnprocessableEntityBody() throws Exception {
        authorizationFailsWith(
                new AuthorizationDeclinedException(
                        "Payment declined for customer CUST-1001: amount 9999.99 exceeds the demo limit of 5000.00"));

        post(
                        """
                        {"customerId":"CUST-1001","amount":9999.99}
                        """)
                .andExpect(status().is(422))
                .andExpect(jsonPath("$", aMapWithSize(3)))
                .andExpect(jsonPath("$.status").value(422))
                .andExpect(jsonPath("$.error").value("Unprocessable Entity"))
                .andExpect(
                        jsonPath("$.message")
                                .value(
                                        "Payment declined for customer CUST-1001: amount 9999.99 exceeds the demo limit of 5000.00"))
                .andExpect(jsonPath("$.path").doesNotExist())
                .andExpect(jsonPath("$.fieldErrors").doesNotExist())
                .andExpect(content().string(not(containsString("AuthorizationDeclinedException"))));
    }

    @Test
    void databaseFailureUsesThreeKeyServiceUnavailableBodyWithoutSqlInternals() throws Exception {
        authorizationFailsWith(
                new DataRetrievalFailureException(
                        "jdbc:postgresql://secret-payment-host/payment_db SQL: SELECT amount FROM payments"));

        post(
                        """
                        {"customerId":"CUST-1001","amount":1499.00}
                        """)
                .andExpect(status().is(503))
                .andExpect(jsonPath("$", aMapWithSize(3)))
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.error").value("Service Unavailable"))
                .andExpect(
                        jsonPath("$.message")
                                .value("Payment storage unavailable; authorization cannot complete"))
                .andExpect(jsonPath("$.path").doesNotExist())
                .andExpect(jsonPath("$.fieldErrors").doesNotExist())
                .andExpect(content().string(not(containsString("secret-payment-host"))))
                .andExpect(content().string(not(containsString("SELECT amount FROM payments"))))
                .andExpect(content().string(not(containsString("DataRetrievalFailureException"))));
    }
}
