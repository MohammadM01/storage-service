package com.objectstorage.common.validation;

import com.objectstorage.common.exception.ApiException;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ContentTypeValidatorTest {

    static byte[] validPngHeader(int width, int height) {
        ByteBuffer buf = ByteBuffer.allocate(33);
        buf.put(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
        buf.putInt(13); // IHDR length
        buf.put(new byte[]{'I', 'H', 'D', 'R'});
        buf.putInt(width);
        buf.putInt(height);
        buf.put((byte) 8); // bit depth
        buf.put((byte) 6); // RGBA color type
        buf.put(new byte[]{0, 0, 0}); // compression, filter, interlace
        buf.putInt(0); // dummy CRC
        return buf.array();
    }

    @Test
    void shouldAcceptValidPdfPngMp4TextAndCsvHeaders() {
        byte[] pdf = "%PDF-1.7\ncontent".getBytes(StandardCharsets.US_ASCII);
        assertEquals("application/pdf",
                ContentTypeValidator.validate("doc.pdf", "application/octet-stream", pdf, pdf.length));
        assertEquals("application/pdf",
                ContentTypeValidator.validate("doc.pdf", "application/pdf", pdf, pdf.length));

        byte[] png = validPngHeader(640, 480);
        assertEquals("image/png",
                ContentTypeValidator.validate("pic.png", "image/png", png, png.length));

        byte[] mp4 = new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm', 0, 0, 2, 0};
        assertEquals("video/mp4",
                ContentTypeValidator.validate("clip.mp4", "video/mp4", mp4, mp4.length));

        byte[] txt = "hello world\n".getBytes(StandardCharsets.UTF_8);
        assertEquals("text/plain",
                ContentTypeValidator.validate("notes.txt", "text/plain", txt, txt.length));

        byte[] csv = "id,name\n1,Alice\n".getBytes(StandardCharsets.UTF_8);
        assertEquals("text/csv",
                ContentTypeValidator.validate("data.csv", "text/csv", csv, csv.length));
    }

    @Test
    void shouldRejectDisallowedExtensionsAndUpfrontMimeMismatch() {
        byte[] exe = "MZdummy".getBytes(StandardCharsets.US_ASCII);
        ApiException ex = assertThrows(ApiException.class,
                () -> ContentTypeValidator.validate("malware.exe", "application/octet-stream", exe, exe.length));
        assertEquals(415, ex.getStatus().value());

        assertThrows(ApiException.class,
                () -> ContentTypeValidator.validateDeclaration("malware.exe", "application/octet-stream"));
        assertThrows(ApiException.class,
                () -> ContentTypeValidator.validateDeclaration("pic.png", "application/pdf"));
    }

    @Test
    void shouldRejectExecutablesAndScriptsDisguisedAsAllowedTypes() {
        byte[] mz = new byte[]{'M', 'Z', (byte) 0x90, 0x00, 0x03, 0x00};
        assertThrows(ApiException.class,
                () -> ContentTypeValidator.validate("report.pdf", "application/pdf", mz, mz.length));

        byte[] elf = new byte[]{0x7F, 'E', 'L', 'F', 0x02, 0x01};
        assertThrows(ApiException.class,
                () -> ContentTypeValidator.validate("report.pdf", "application/pdf", elf, elf.length));

        byte[] shebang = "#!/bin/sh\necho pwn\n".getBytes(StandardCharsets.UTF_8);
        assertThrows(ApiException.class,
                () -> ContentTypeValidator.validate("notes.txt", "text/plain", shebang, shebang.length));

        byte[] lnk = new byte[]{0x4C, 0x00, 0x00, 0x00, 0x01, 0x14, 0x02, 0x00};
        assertThrows(ApiException.class,
                () -> ContentTypeValidator.validate("fake.pdf", "application/pdf", lnk, lnk.length));

        byte[] macho = new byte[]{(byte) 0xCF, (byte) 0xFA, (byte) 0xED, (byte) 0xFE, 0x07, 0x00};
        assertThrows(ApiException.class,
                () -> ContentTypeValidator.validate("fake.mp4", "video/mp4", macho, macho.length));
    }

    @Test
    void shouldRejectMismatchedMagicBytesAndHtmlSvgOrXmlInText() {
        byte[] fakePdf = "not really a pdf".getBytes(StandardCharsets.UTF_8);
        assertThrows(ApiException.class,
                () -> ContentTypeValidator.validate("fake.pdf", "application/pdf", fakePdf, fakePdf.length));

        byte[] html = "<!doctype html><html><body>x</body></html>".getBytes(StandardCharsets.UTF_8);
        assertThrows(ApiException.class,
                () -> ContentTypeValidator.validate("evil.txt", "text/plain", html, html.length));

        byte[] bomSvg = "\uFEFF<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>".getBytes(StandardCharsets.UTF_8);
        assertThrows(ApiException.class,
                () -> ContentTypeValidator.validate("evil.csv", "text/csv", bomSvg, bomSvg.length));

        byte[] xml = "<?xml version=\"1.0\"?><root/>".getBytes(StandardCharsets.UTF_8);
        assertThrows(ApiException.class,
                () -> ContentTypeValidator.validate("evil.txt", "text/plain", xml, xml.length));
    }

    @Test
    void shouldRejectInvalidMp4BoxOrNonPrintableBrand() {
        byte[] badSize = new byte[]{0, 0, 0, 4, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};
        assertThrows(ApiException.class,
                () -> ContentTypeValidator.validate("bad.mp4", "video/mp4", badSize, badSize.length));

        byte[] badBrand = new byte[]{0, 0, 0, 16, 'f', 't', 'y', 'p', 0x01, 0x02, 0x03, 0x04};
        assertThrows(ApiException.class,
                () -> ContentTypeValidator.validate("bad.mp4", "video/mp4", badBrand, badBrand.length));
    }

    @Test
    void shouldRejectGlaringDeclaredMimeMismatchAndOversizedPngInHeader() {
        byte[] png = validPngHeader(640, 480);
        assertThrows(ApiException.class,
                () -> ContentTypeValidator.validate("pic.png", "application/pdf", png, png.length));

        byte[] bombPng = validPngHeader(20_000, 20_000);
        ApiException ex = assertThrows(ApiException.class,
                () -> ContentTypeValidator.validate("bomb.png", "image/png", bombPng, bombPng.length));
        assertEquals("IMAGE_DIMENSIONS_EXCEEDED", ex.getErrorCode());
        assertEquals(422, ex.getStatus().value());
    }
}
