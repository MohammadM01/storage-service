package com.objectstorage.common.validation;

import com.objectstorage.common.exception.ApiException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImageDimensionValidatorTest {

    private static byte[] buildPng(int width, int height) {
        ByteBuffer buf = ByteBuffer.allocate(33);
        buf.put(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
        buf.putInt(13);
        buf.put(new byte[]{'I', 'H', 'D', 'R'});
        buf.putInt(width);
        buf.putInt(height);
        buf.put((byte) 8);
        buf.put((byte) 6);
        buf.put(new byte[]{0, 0, 0});
        buf.putInt(0);
        return buf.array();
    }

    private static byte[] buildWebpVp8x(int width, int height) {
        byte[] h = new byte[30];
        h[0] = 'R'; h[1] = 'I'; h[2] = 'F'; h[3] = 'F';
        h[8] = 'W'; h[9] = 'E'; h[10] = 'B'; h[11] = 'P';
        h[12] = 'V'; h[13] = 'P'; h[14] = '8'; h[15] = 'X';
        int w = width - 1;
        int ht = height - 1;
        h[24] = (byte) (w & 0xFF);
        h[25] = (byte) ((w >>> 8) & 0xFF);
        h[26] = (byte) ((w >>> 16) & 0xFF);
        h[27] = (byte) (ht & 0xFF);
        h[28] = (byte) ((ht >>> 8) & 0xFF);
        h[29] = (byte) ((ht >>> 16) & 0xFF);
        return h;
    }

    private static byte[] buildJpeg(int width, int height, int app0PaddingBytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xFF); out.write(0xD8); // SOI
        if (app0PaddingBytes > 0) {
            int rem = app0PaddingBytes;
            while (rem > 0) {
                int chunk = Math.min(rem, 40_000);
                int segLen = chunk + 2;
                out.write(0xFF); out.write(0xE0);
                out.write((segLen >>> 8) & 0xFF); out.write(segLen & 0xFF);
                for (int i = 0; i < chunk; i++) {
                    out.write(0);
                }
                rem -= chunk;
            }
        }
        // SOF0 segment: length=11 (2 len + 1 precision + 2 height + 2 width + 1 components + 3 comp info)
        out.write(0xFF); out.write(0xC0);
        out.write(0x00); out.write(0x0B);
        out.write(0x08);
        out.write((height >>> 8) & 0xFF); out.write(height & 0xFF);
        out.write((width >>> 8) & 0xFF); out.write(width & 0xFF);
        out.write(0x01); out.write(0x01); out.write(0x11); out.write(0x00);
        out.write(0xFF); out.write(0xDA); // SOS
        return out.toByteArray();
    }

    @Test
    void shouldAcceptValidPngWebpAndJpegDimensions() {
        byte[] png = buildPng(1920, 1080);
        assertTrue(ImageDimensionValidator.validateHeaderIfPresent("png", png, png.length));

        byte[] webp = buildWebpVp8x(2560, 1440);
        assertTrue(ImageDimensionValidator.validateHeaderIfPresent("webp", webp, webp.length));

        byte[] jpg = buildJpeg(4000, 3000, 0);
        assertTrue(ImageDimensionValidator.validateHeaderIfPresent("jpg", jpg, jpg.length));
        ImageDimensionValidator.validateStream("jpg", new ByteArrayInputStream(jpg));
    }

    @Test
    void shouldRejectExcessiveWidthHeightAndPixelCount() {
        byte[] tooWidePng = buildPng(ImageDimensionValidator.MAX_WIDTH + 1, 100);
        ApiException ex1 = assertThrows(ApiException.class,
                () -> ImageDimensionValidator.validateHeaderIfPresent("png", tooWidePng, tooWidePng.length));
        assertEquals("IMAGE_DIMENSIONS_EXCEEDED", ex1.getErrorCode());

        // Within width/height individually (10000 <= 16384) but 100M pixels > 64M limit!
        byte[] tooManyPixels = buildPng(10_000, 10_000);
        ApiException ex2 = assertThrows(ApiException.class,
                () -> ImageDimensionValidator.validateHeaderIfPresent("png", tooManyPixels, tooManyPixels.length));
        assertEquals("IMAGE_DIMENSIONS_EXCEEDED", ex2.getErrorCode());

        byte[] hugeWebp = buildWebpVp8x(12_000, 12_000);
        assertThrows(ApiException.class,
                () -> ImageDimensionValidator.validateHeaderIfPresent("webp", hugeWebp, hugeWebp.length));
    }

    @Test
    void shouldDeferJpegPastPeekBufferAndRejectOversizedDuringStreamValidation() {
        byte[] jpeg = buildJpeg(12_000, 12_000, 16_000);
        assertFalse(ImageDimensionValidator.validateHeaderIfPresent("jpeg", jpeg, 8_192));
        ApiException ex = assertThrows(ApiException.class,
                () -> ImageDimensionValidator.validateStream("jpeg", new ByteArrayInputStream(jpeg)));
        assertEquals("IMAGE_DIMENSIONS_EXCEEDED", ex.getErrorCode());
    }

    @Test
    void shouldRejectMalformedImagesAndMissingSofBeforeSos() {
        byte[] truncatedPng = new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13};
        assertThrows(ApiException.class,
                () -> ImageDimensionValidator.validateHeaderIfPresent("png", truncatedPng, truncatedPng.length));

        byte[] sosOnlyJpeg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xDA, 0x00, 0x02};
        assertThrows(ApiException.class,
                () -> ImageDimensionValidator.validateStream("jpg", new ByteArrayInputStream(sosOnlyJpeg)));
    }
}

