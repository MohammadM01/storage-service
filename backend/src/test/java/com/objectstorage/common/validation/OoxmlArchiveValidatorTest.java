package com.objectstorage.common.validation;

import com.objectstorage.common.exception.ApiException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OoxmlArchiveValidatorTest {

    static byte[] buildZip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            for (var e : entries.entrySet()) {
                ZipEntry ze = new ZipEntry(e.getKey());
                zos.putNextEntry(ze);
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
        return out.toByteArray();
    }

    static byte[] validDocx() throws IOException {
        return buildZip(Map.of(
                "[Content_Types].xml",
                "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>".getBytes(StandardCharsets.UTF_8),
                "_rels/.rels",
                "<Relationships/>".getBytes(StandardCharsets.UTF_8),
                "word/document.xml",
                "<w:document><w:body><w:p><w:r><w:t>Hello OBSTRIX</w:t></w:r></w:p></w:body></w:document>".getBytes(StandardCharsets.UTF_8)
        ));
    }

    static byte[] validXlsx() throws IOException {
        return buildZip(Map.of(
                "[Content_Types].xml",
                "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/></Types>".getBytes(StandardCharsets.UTF_8),
                "_rels/.rels",
                "<Relationships/>".getBytes(StandardCharsets.UTF_8),
                "xl/workbook.xml",
                "<workbook/>".getBytes(StandardCharsets.UTF_8)
        ));
    }

    static byte[] validPptx() throws IOException {
        return buildZip(Map.of(
                "[Content_Types].xml",
                "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Override PartName=\"/ppt/presentation.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml\"/></Types>".getBytes(StandardCharsets.UTF_8),
                "_rels/.rels",
                "<Relationships/>".getBytes(StandardCharsets.UTF_8),
                "ppt/presentation.xml",
                "<p:presentation/>".getBytes(StandardCharsets.UTF_8)
        ));
    }

    @Test
    void shouldAcceptValidDocxXlsxAndPptx() throws IOException {
        assertDoesNotThrow(() -> OoxmlArchiveValidator.validate(
                "docx", new ByteArrayInputStream(validDocx()), OoxmlArchiveValidator.MAX_SIMPLE_TOTAL_UNCOMPRESSED_BYTES));
        assertDoesNotThrow(() -> OoxmlArchiveValidator.validate(
                "xlsx", new ByteArrayInputStream(validXlsx()), OoxmlArchiveValidator.MAX_SIMPLE_TOTAL_UNCOMPRESSED_BYTES));
        assertDoesNotThrow(() -> OoxmlArchiveValidator.validate(
                "pptx", new ByteArrayInputStream(validPptx()), OoxmlArchiveValidator.MAX_SIMPLE_TOTAL_UNCOMPRESSED_BYTES));
    }

    @Test
    void shouldRejectGenericZipAndCrossTypeOfficeMismatch() throws IOException {
        byte[] genericZip = buildZip(Map.of("hello.txt", "just a zip".getBytes(StandardCharsets.UTF_8)));
        ApiException ex = assertThrows(ApiException.class, () -> OoxmlArchiveValidator.validate(
                "docx", new ByteArrayInputStream(genericZip), OoxmlArchiveValidator.MAX_SIMPLE_TOTAL_UNCOMPRESSED_BYTES));
        assertEquals("INVALID_ARCHIVE_STRUCTURE", ex.getErrorCode());
        assertEquals(422, ex.getStatus().value());

        byte[] xlsx = validXlsx();
        assertThrows(ApiException.class, () -> OoxmlArchiveValidator.validate(
                "docx", new ByteArrayInputStream(xlsx), OoxmlArchiveValidator.MAX_SIMPLE_TOTAL_UNCOMPRESSED_BYTES));
    }

    @Test
    void shouldRejectZipSlipMacrosNestedArchivesAndExecutables() throws IOException {
        byte[] zipSlip = buildZip(Map.of(
                "[Content_Types].xml", "<Types><Override ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>".getBytes(StandardCharsets.UTF_8),
                "_rels/.rels", "<Relationships/>".getBytes(StandardCharsets.UTF_8),
                "word/document.xml", "<w:document/>".getBytes(StandardCharsets.UTF_8),
                "../evil.txt", "escape".getBytes(StandardCharsets.UTF_8)
        ));
        assertThrows(ApiException.class, () -> OoxmlArchiveValidator.validate(
                "docx", new ByteArrayInputStream(zipSlip), OoxmlArchiveValidator.MAX_SIMPLE_TOTAL_UNCOMPRESSED_BYTES));

        byte[] macroDoc = buildZip(Map.of(
                "[Content_Types].xml", "<Types><Override ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>".getBytes(StandardCharsets.UTF_8),
                "_rels/.rels", "<Relationships/>".getBytes(StandardCharsets.UTF_8),
                "word/document.xml", "<w:document/>".getBytes(StandardCharsets.UTF_8),
                "word/vbaProject.bin", new byte[]{1, 2, 3, 4}
        ));
        assertThrows(ApiException.class, () -> OoxmlArchiveValidator.validate(
                "docx", new ByteArrayInputStream(macroDoc), OoxmlArchiveValidator.MAX_SIMPLE_TOTAL_UNCOMPRESSED_BYTES));

        byte[] nestedZip = buildZip(Map.of(
                "[Content_Types].xml", "<Types><Override ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>".getBytes(StandardCharsets.UTF_8),
                "_rels/.rels", "<Relationships/>".getBytes(StandardCharsets.UTF_8),
                "word/document.xml", "<w:document/>".getBytes(StandardCharsets.UTF_8),
                "word/media/nested.bin", buildZip(Map.of("a.txt", "nested".getBytes(StandardCharsets.UTF_8)))
        ));
        assertThrows(ApiException.class, () -> OoxmlArchiveValidator.validate(
                "docx", new ByteArrayInputStream(nestedZip), OoxmlArchiveValidator.MAX_SIMPLE_TOTAL_UNCOMPRESSED_BYTES));

        byte[] exeInside = buildZip(Map.of(
                "[Content_Types].xml", "<Types><Override ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>".getBytes(StandardCharsets.UTF_8),
                "_rels/.rels", "<Relationships/>".getBytes(StandardCharsets.UTF_8),
                "word/document.xml", "<w:document/>".getBytes(StandardCharsets.UTF_8),
                "word/payload.exe", new byte[]{'M', 'Z', 0, 0}
        ));
        assertThrows(ApiException.class, () -> OoxmlArchiveValidator.validate(
                "docx", new ByteArrayInputStream(exeInside), OoxmlArchiveValidator.MAX_SIMPLE_TOTAL_UNCOMPRESSED_BYTES));
    }

    @Test
    void shouldRejectXxeDirectiveInContentTypesXml() throws IOException {
        byte[] xxeDoc = buildZip(Map.of(
                "[Content_Types].xml",
                "<!DOCTYPE Types [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><Types><Override ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>".getBytes(StandardCharsets.UTF_8),
                "_rels/.rels", "<Relationships/>".getBytes(StandardCharsets.UTF_8),
                "word/document.xml", "<w:document/>".getBytes(StandardCharsets.UTF_8)
        ));
        assertThrows(ApiException.class, () -> OoxmlArchiveValidator.validate(
                "docx", new ByteArrayInputStream(xxeDoc), OoxmlArchiveValidator.MAX_SIMPLE_TOTAL_UNCOMPRESSED_BYTES));
    }

    @Test
    void shouldRejectHighlyCompressedZipBombRatio() throws IOException {
        // 3 MiB of zeroes compresses to a few kilobytes (ratio >> 100:1)
        byte[] bombData = new byte[3 * 1024 * 1024];
        byte[] bomb = buildZip(Map.of(
                "[Content_Types].xml",
                "<Types><Override ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>".getBytes(StandardCharsets.UTF_8),
                "_rels/.rels", "<Relationships/>".getBytes(StandardCharsets.UTF_8),
                "word/document.xml", bombData
        ));
        ApiException ex = assertThrows(ApiException.class, () -> OoxmlArchiveValidator.validate(
                "docx", new ByteArrayInputStream(bomb), OoxmlArchiveValidator.MAX_SIMPLE_TOTAL_UNCOMPRESSED_BYTES));
        assertEquals("INVALID_ARCHIVE_STRUCTURE", ex.getErrorCode());
    }
}

