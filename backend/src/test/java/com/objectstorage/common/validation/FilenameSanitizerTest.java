package com.objectstorage.common.validation;

import com.objectstorage.common.exception.ApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FilenameSanitizerTest {

    @Test
    void shouldDecodePercentEncodedValidFilename() {
        assertEquals("quarterly report 2026.pdf",
                FilenameSanitizer.decodeAndValidate("quarterly%20report%202026.pdf"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "../secret.pdf",
            "..\\secret.pdf",
            "dir/report.pdf",
            "dir\\report.pdf",
            "report%2F2026.pdf",
            "report%2E%2E.pdf",
            "bad%00name.txt",
            "CON.txt",
            "nul.pdf",
            "LPT1.csv",
            "."
    })
    void shouldRejectUnsafeOrReservedFilenames(String rawHeader) {
        ApiException ex = assertThrows(ApiException.class, () -> FilenameSanitizer.decodeAndValidate(rawHeader));
        assertEquals(400, ex.getStatus().value());
        assertEquals("INVALID_FILENAME", ex.getErrorCode());
    }

    @Test
    void shouldRejectFilenameExceeding255Characters() {
        String longName = "a".repeat(252) + ".pdf";
        assertThrows(ApiException.class, () -> FilenameSanitizer.validate(longName));
    }

    @Test
    void shouldAppendNumericSuffixPreservingExtensionAndBounds() {
        assertEquals("report (1).pdf", FilenameSanitizer.appendNumericSuffix("report.pdf", 1));
        assertEquals("readme (2)", FilenameSanitizer.appendNumericSuffix("readme", 2));
        String maxed = "a".repeat(251) + ".pdf";
        String suffixed = FilenameSanitizer.appendNumericSuffix(maxed, 12);
        assertEquals(255, suffixed.length());
        assertEquals(".pdf", suffixed.substring(suffixed.length() - 4));
    }

    @Test
    void shouldProduceSafeAsciiFallback() {
        assertEquals("caf__report_1_.pdf", FilenameSanitizer.asciiFallback("café;report\"1\\.pdf"));
    }
}
