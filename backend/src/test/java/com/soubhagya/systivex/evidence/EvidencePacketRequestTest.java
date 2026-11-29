package com.soubhagya.systivex.evidence;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Input-boundary tests for the evidence packet request. */
class EvidencePacketRequestTest {

    private final Locale originalLocale = Locale.getDefault();

    @AfterEach
    void restoreDefaultLocale() {
        Locale.setDefault(originalLocale);
    }

    @Test
    void includeTypesParsingIsLocaleIndependent() {
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));

        EvidencePacketRequest request =
                new EvidencePacketRequest(
                        EvidenceMode.BASELINE,
                        List.of("svc:a"),
                        null,
                        List.of("service", "api", "database"),
                        List.of(),
                        null,
                        null,
                        false);

        assertThat(request.includeTypes()).containsExactly("service", "api", "database");
    }
}
