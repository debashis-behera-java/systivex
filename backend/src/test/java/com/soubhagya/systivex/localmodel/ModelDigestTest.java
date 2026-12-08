package com.soubhagya.systivex.localmodel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class ModelDigestTest {
    private static final String HEX = "0123456789abcdef".repeat(4);

    @Test
    void acceptsLowercaseSha256() {
        assertThatCode(() -> ModelDigest.validate("sha256:" + HEX)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @MethodSource("malformedDigests")
    void rejectsMalformedDigests(String digest) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ModelDigest.validate(digest))
                .withMessage("expectedDigest must be an Ollama SHA-256 digest of the form "
                        + "sha256:<64 lowercase hex characters>");
    }

    private static Stream<String> malformedDigests() {
        return Stream.of(
                "sha256:" + HEX.substring(1),
                "sha256:" + HEX + "a",
                "sha256:" + HEX.substring(0, 63) + "F",
                "sha256:" + HEX.substring(0, 63) + "g",
                "sha512:" + HEX,
                "sha256:" + HEX.substring(0, 32) + " " + HEX.substring(33));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t\n"})
    void rejectsMissingDigests(String digest) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ModelDigest.validate(digest))
                .withMessage("expectedDigest must not be blank");
    }
}
