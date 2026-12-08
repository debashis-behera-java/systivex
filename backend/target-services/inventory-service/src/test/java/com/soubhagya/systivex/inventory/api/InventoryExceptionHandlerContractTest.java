package com.soubhagya.systivex.inventory.api;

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

import com.soubhagya.systivex.inventory.InventoryReservationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

/** HTTP contract of InventoryExceptionHandler: five keys for 400, three for 422/503. */
class InventoryExceptionHandlerContractTest {

    private InventoryReservationService reservations;
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        reservations = mock(InventoryReservationService.class);
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        mvc =
                MockMvcBuilders.standaloneSetup(new InventoryController(reservations))
                        .setValidator(validator)
                        .setControllerAdvice(new InventoryExceptionHandler())
                        .build();
    }

    private ResultActions post(String body) throws Exception {
        return mvc.perform(
                MockMvcRequestBuilders.post("/internal/v1/inventory/reserve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body));
    }

    private void reservationFailsWith(RuntimeException failure) {
        when(reservations.reserve(any(ReserveRequest.class))).thenThrow(failure);
    }

    @Test
    void validationFailureUsesValidationEnvelope() throws Exception {
        post(
                        """
                        {"productId":"","quantity":0}
                        """)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$", aMapWithSize(5)))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(jsonPath("$.message").value("Request validation failed"))
                .andExpect(jsonPath("$.path").value("/internal/v1/inventory/reserve"))
                .andExpect(jsonPath("$.fieldErrors", aMapWithSize(2)))
                .andExpect(jsonPath("$.fieldErrors", hasKey("productId")))
                .andExpect(jsonPath("$.fieldErrors", hasKey("quantity")))
                .andExpect(content().string(not(containsString("stackTrace"))));
    }

    @Test
    void unknownProductUsesThreeKeyUnprocessableEntityBody() throws Exception {
        reservationFailsWith(
                new ReservationRejectedException(
                        "Unknown product MISSING-SKU: no stock record exists"));

        post(
                        """
                        {"productId":"MISSING-SKU","quantity":1}
                        """)
                .andExpect(status().is(422))
                .andExpect(jsonPath("$", aMapWithSize(3)))
                .andExpect(jsonPath("$.status").value(422))
                .andExpect(jsonPath("$.error").value("Unprocessable Entity"))
                .andExpect(
                        jsonPath("$.message")
                                .value("Unknown product MISSING-SKU: no stock record exists"))
                .andExpect(jsonPath("$.path").doesNotExist())
                .andExpect(jsonPath("$.fieldErrors").doesNotExist())
                .andExpect(content().string(not(containsString("ReservationRejectedException"))));
    }

    @Test
    void insufficientStockUsesThreeKeyUnprocessableEntityBody() throws Exception {
        reservationFailsWith(
                new ReservationRejectedException(
                        "Insufficient stock for product SKU-1001: requested 99, only 10 available"));

        post(
                        """
                        {"productId":"SKU-1001","quantity":99}
                        """)
                .andExpect(status().is(422))
                .andExpect(jsonPath("$", aMapWithSize(3)))
                .andExpect(jsonPath("$.status").value(422))
                .andExpect(jsonPath("$.error").value("Unprocessable Entity"))
                .andExpect(
                        jsonPath("$.message")
                                .value(
                                        "Insufficient stock for product SKU-1001: requested 99, only 10 available"))
                .andExpect(jsonPath("$.path").doesNotExist())
                .andExpect(jsonPath("$.fieldErrors").doesNotExist());
    }

    @Test
    void databaseFailureUsesThreeKeyServiceUnavailableBodyWithoutSqlInternals() throws Exception {
        reservationFailsWith(
                new DataRetrievalFailureException(
                        "jdbc:postgresql://secret-inventory-host/inventory_db SQL: SELECT stock FROM inventory_items"));

        post(
                        """
                        {"productId":"SKU-1001","quantity":1}
                        """)
                .andExpect(status().is(503))
                .andExpect(jsonPath("$", aMapWithSize(3)))
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.error").value("Service Unavailable"))
                .andExpect(
                        jsonPath("$.message")
                                .value("Inventory storage unavailable; reservation cannot complete"))
                .andExpect(jsonPath("$.path").doesNotExist())
                .andExpect(jsonPath("$.fieldErrors").doesNotExist())
                .andExpect(content().string(not(containsString("secret-inventory-host"))))
                .andExpect(content().string(not(containsString("SELECT stock FROM inventory_items"))))
                .andExpect(content().string(not(containsString("DataRetrievalFailureException"))));
    }
}
