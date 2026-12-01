package com.soubhagya.systivex.gateway.api;

import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

/** HTTP contract of the gateway's validation envelope, its own 502 body, and downstream 4xx pass-through. */
class GatewayExceptionHandlerContractTest {

    private static final String VALID_REQUEST =
            """
            {"productId":"SKU-1001","quantity":1,"customerId":"CUST-1001","amount":1499.00}
            """;

    private RestClient orderClient;
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        orderClient = mock(RestClient.class, RETURNS_DEEP_STUBS);
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        mvc =
                MockMvcBuilders.standaloneSetup(new CheckoutController(orderClient))
                        .setValidator(validator)
                        .setControllerAdvice(new GatewayExceptionHandler())
                        .build();
    }

    private void downstreamFailsWith(RuntimeException failure) {
        when(orderClient
                        .post()
                        .uri("/api/v1/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(any(CheckoutRequest.class))
                        .retrieve()
                        .body(String.class))
                .thenThrow(failure);
    }

    @Test
    void validationFailureUsesValidationEnvelope() throws Exception {
        mvc.perform(
                        post("/api/v1/checkout")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"productId":"","quantity":0,"customerId":"","amount":null}
                                        """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$", aMapWithSize(5)))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(jsonPath("$.message").value("Request validation failed"))
                .andExpect(jsonPath("$.path").value("/api/v1/checkout"))
                .andExpect(jsonPath("$.fieldErrors", aMapWithSize(4)))
                .andExpect(jsonPath("$.fieldErrors", hasKey("productId")))
                .andExpect(jsonPath("$.fieldErrors", hasKey("quantity")))
                .andExpect(jsonPath("$.fieldErrors", hasKey("customerId")))
                .andExpect(jsonPath("$.fieldErrors", hasKey("amount")))
                .andExpect(content().string(not(containsString("stackTrace"))));
    }

    @Test
    void downstreamServerErrorBecomesControlled502() throws Exception {
        String leakedDownstreamBody =
                "{\"exception\":\"NullPointerException\",\"stack\":\"at com.soubhagya.secret\"}";
        downstreamFailsWith(
                new HttpServerErrorException(
                        HttpStatus.INTERNAL_SERVER_ERROR,
                        "Internal Server Error",
                        leakedDownstreamBody.getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8));

        mvc.perform(
                        post("/api/v1/checkout")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(VALID_REQUEST))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$", aMapWithSize(3)))
                .andExpect(jsonPath("$.status").value(502))
                .andExpect(jsonPath("$.error").value("Bad Gateway"))
                .andExpect(jsonPath("$.message").value("Checkout failed: order service unavailable"))
                .andExpect(jsonPath("$.path").doesNotExist())
                .andExpect(jsonPath("$.fieldErrors").doesNotExist())
                .andExpect(content().string(not(containsString("NullPointerException"))))
                .andExpect(content().string(not(containsString("at com.soubhagya"))));
    }

    @Test
    void connectivityFailureBecomesControlled502() throws Exception {
        downstreamFailsWith(
                new ResourceAccessException("connect timed out to internal-order-host:8082"));

        mvc.perform(
                        post("/api/v1/checkout")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(VALID_REQUEST))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$", aMapWithSize(3)))
                .andExpect(jsonPath("$.status").value(502))
                .andExpect(jsonPath("$.error").value("Bad Gateway"))
                .andExpect(jsonPath("$.message").value("Checkout failed: order service unavailable"))
                .andExpect(jsonPath("$.path").doesNotExist())
                .andExpect(jsonPath("$.fieldErrors").doesNotExist())
                .andExpect(content().string(not(containsString("internal-order-host"))))
                .andExpect(content().string(not(containsString("ResourceAccessException"))));
    }

    @Test
    void downstreamClientErrorPassesThroughUnchanged() throws Exception {
        String downstreamBody =
                """
                {"status":422,"error":"Unprocessable Entity","message":"demo rejection"}
                """;
        downstreamFailsWith(
                new HttpClientErrorException(
                        HttpStatusCode.valueOf(422),
                        "Unprocessable Entity",
                        downstreamBody.getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8));

        mvc.perform(
                        post("/api/v1/checkout")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(VALID_REQUEST))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$", aMapWithSize(3)))
                .andExpect(jsonPath("$.status").value(422))
                .andExpect(jsonPath("$.error").value("Unprocessable Entity"))
                .andExpect(jsonPath("$.message").value("demo rejection"))
                .andExpect(jsonPath("$.path").doesNotExist())
                .andExpect(jsonPath("$.fieldErrors").doesNotExist());
    }
}
