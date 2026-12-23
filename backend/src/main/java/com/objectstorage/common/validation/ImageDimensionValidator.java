package com.objectstorage.common.validation;

import com.objectstorage.common.exception.ApiException;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.io.InputStream;
import java.util.Set;

/**
 * Bounded, metadata-only image dimension and decoded-pixel validator for PNG, JPEG, and WEBP.
 *
 * Inspects image headers directly without decoding pixel buffers into heap memory,
 * mitigating decompression-bomb and excessive-allocation uploads.
 */
public final class ImageDimensionValidator {

    public static final int MAX_WIDTH = 16_384;
    public static final int MAX_HEIGHT = 16_384;
    public static final long MAX_TOTAL_PIXELS = 64_000_000L; // ~256 MiB max decoded RGBA
    static final long MAX_JPEG_METADATA_SCAN_BYTES = 2L * 1024L * 1024L;

    private static final byte[] PNG_SIG = new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    private static final Set<Integer> PNG_BIT_DEPTHS = Set.of(1, 2, 4, 8, 16);
    private static final Set<Integer> PNG_COLOR_TYPES = Set.of(0, 2, 3, 4, 6);

    private ImageDimensionValidator() {
    }

    public record Dimensions(int width, int height) {
    }

    /**
     * Validates PNG/WEBP headers completely and JPEG headers if SOF appears inside {@code header}.
     * Returns {@code true} when dimensions were confirmed, or {@code false} if JPEG SOF lies past
     * the bounded peek buffer and must be checked during stream validation.
     */
    public static boolean validateHeaderIfPresent(String ext, byte[] header, int len) {
        return switch (ext) {
            case "png" -> {
                enforceBounds(parsePng(header, len));
                yield true;
            }
            case "webp" -> {
                enforceBounds(parseWebp(header, len));
                yield true;
            }
            case "jpg", "jpeg" -> {
                Dimensions d = tryParseJpegPrefix(header, len);
                if (d != null) {
                    enforceBounds(d);
                    yield true;
                }
                yield false;
            }
            default -> true;
        };
    }

    /**
     * Full bounded metadata-only validation from a stream (never decodes pixel data).
     */
    public static void validateStream(String ext, InputStream in) {
        switch (ext) {
            case "png" -> {
                byte[] buf = readUpTo(in, 32);
                enforceBounds(parsePng(buf, buf.length));
            }
            case "webp" -> {
                byte[] buf = readUpTo(in, 64);
                enforceBounds(parseWebp(buf, buf.length));
            }
            case "jpg", "jpeg" -> enforceBounds(parseJpegStream(in));
            default -> {
            }
        }
    }

    private static void enforceBounds(Dimensions d) {
        if (d.width() <= 0 || d.height() <= 0) {
            throw invalidDimensions("Image dimensions are invalid.");
        }
        if (d.width() > MAX_WIDTH || d.height() > MAX_HEIGHT) {
            throw invalidDimensions("Image dimensions exceed the allowed maximum.");
        }
        long pixels = (long) d.width() * (long) d.height();
        if (pixels > MAX_TOTAL_PIXELS) {
            throw invalidDimensions("Image pixel count exceeds the allowed maximum.");
        }
    }

    private static Dimensions parsePng(byte[] h, int len) {
        // 8-byte signature + 4-byte length + 4-byte "IHDR" + 13-byte IHDR data = 29 bytes minimum
        if (len < 29) {
            throw invalidDimensions("PNG header is incomplete or malformed.");
        }
        for (int i = 0; i < PNG_SIG.length; i++) {
            if (h[i] != PNG_SIG[i]) {
                throw invalidDimensions("PNG signature is invalid.");
            }
        }
        long chunkLen = readUInt32BE(h, 8);
        if (chunkLen != 13L
                || h[12] != 'I' || h[13] != 'H' || h[14] != 'D' || h[15] != 'R') {
            throw invalidDimensions("PNG header chunk is missing or invalid.");
        }
        long w = readUInt32BE(h, 16);
        long ht = readUInt32BE(h, 20);
        int bitDepth = h[24] & 0xFF;
        int colorType = h[25] & 0xFF;
        if (!PNG_BIT_DEPTHS.contains(bitDepth) || !PNG_COLOR_TYPES.contains(colorType)) {
            throw invalidDimensions("PNG header attributes are invalid.");
        }
        if (w <= 0 || ht <= 0 || w > Integer.MAX_VALUE || ht > Integer.MAX_VALUE) {
            throw invalidDimensions("PNG dimensions exceed the allowed maximum.");
        }
        return new Dimensions((int) w, (int) ht);
    }

    private static Dimensions parseWebp(byte[] h, int len) {
        if (len < 20
                || h[0] != 'R' || h[1] != 'I' || h[2] != 'F' || h[3] != 'F'
                || h[8] != 'W' || h[9] != 'E' || h[10] != 'B' || h[11] != 'P') {
            throw invalidDimensions("WEBP header is incomplete or malformed.");
        }
        String chunk = new String(new char[]{(char) h[12], (char) h[13], (char) h[14], (char) h[15]});
        return switch (chunk) {
            case "VP8X" -> {
                if (len < 30) {
                    throw invalidDimensions("WEBP VP8X header is incomplete.");
                }
                int w = readUInt24LE(h, 24) + 1;
                int ht = readUInt24LE(h, 27) + 1;
                yield new Dimensions(w, ht);
            }
            case "VP8 " -> {
                if (len < 30) {
                    throw invalidDimensions("WEBP VP8 header is incomplete.");
                }
                // VP8 keyframe sync code 0x9D 0x01 0x2A at payload offset 3 (buffer offset 23)
                if ((h[23] & 0xFF) != 0x9D || (h[24] & 0xFF) != 0x01 || (h[25] & 0xFF) != 0x2A) {
                    throw invalidDimensions("WEBP VP8 frame header is invalid.");
                }
                int w = readUInt16LE(h, 26) & 0x3FFF;
                int ht = readUInt16LE(h, 28) & 0x3FFF;
                yield new Dimensions(w, ht);
            }
            case "VP8L" -> {
                if (len < 25 || (h[20] & 0xFF) != 0x2F) {
                    throw invalidDimensions("WEBP VP8L header is incomplete or invalid.");
                }
                long bits = readUInt32LE(h, 21);
                int w = (int) (bits & 0x3FFFL) + 1;
                int ht = (int) ((bits >>> 14) & 0x3FFFL) + 1;
                yield new Dimensions(w, ht);
            }
            default -> throw invalidDimensions("WEBP format header is unsupported or malformed.");
        };
    }

    private static Dimensions tryParseJpegPrefix(byte[] h, int len) {
        if (len < 4 || (h[0] & 0xFF) != 0xFF || (h[1] & 0xFF) != 0xD8) {
            throw invalidDimensions("JPEG signature is invalid.");
        }
        int pos = 2;
        while (pos < len) {
            // Skip fill bytes until 0xFF marker prefix
            int b = h[pos++] & 0xFF;
            if (b != 0xFF) {
                throw invalidDimensions("JPEG marker structure is invalid.");
            }
            while (pos < len && (h[pos] & 0xFF) == 0xFF) {
                pos++;
            }
            if (pos >= len) {
                return null;
            }
            int marker = h[pos++] & 0xFF;
            if (marker == 0x00 || marker == 0xD8 || marker == 0xD9 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                if (marker == 0xD9) {
                    throw invalidDimensions("JPEG ended before frame dimensions.");
                }
                continue;
            }
            if (marker == 0xDA) { // Start of Scan before SOF
                throw invalidDimensions("JPEG is missing frame dimension metadata.");
            }
            if (pos + 2 > len) {
                return null;
            }
            int segLen = ((h[pos] & 0xFF) << 8) | (h[pos + 1] & 0xFF);
            if (segLen < 2) {
                throw invalidDimensions("JPEG segment length is invalid.");
            }
            if (isSofMarker(marker)) {
                if (pos + 7 > len) {
                    return null;
                }
                int ht = ((h[pos + 3] & 0xFF) << 8) | (h[pos + 4] & 0xFF);
                int w = ((h[pos + 5] & 0xFF) << 8) | (h[pos + 6] & 0xFF);
                return new Dimensions(w, ht);
            }
            pos += segLen;
        }
        return null;
    }

    private static Dimensions parseJpegStream(InputStream in) {
        try {
            int b0 = in.read();
            int b1 = in.read();
            if (b0 != 0xFF || b1 != 0xD8) {
                throw invalidDimensions("JPEG signature is invalid.");
            }
            long scanned = 2L;
            while (scanned <= MAX_JPEG_METADATA_SCAN_BYTES) {
                int prefix = in.read();
                scanned++;
                if (prefix == -1) {
                    throw invalidDimensions("JPEG header ended prematurely.");
                }
                if (prefix != 0xFF) {
                    throw invalidDimensions("JPEG marker structure is invalid.");
                }
                int marker = in.read();
                scanned++;
                while (marker == 0xFF) {
                    marker = in.read();
                    scanned++;
                    if (scanned > MAX_JPEG_METADATA_SCAN_BYTES) {
                        throw invalidDimensions("JPEG metadata exceeds the allowed scan limit.");
                    }
                }
                if (marker == -1 || marker == 0xD9) {
                    throw invalidDimensions("JPEG ended before frame dimensions.");
                }
                if (marker == 0x00 || marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                    continue;
                }
                if (marker == 0xDA) {
                    throw invalidDimensions("JPEG is missing frame dimension metadata.");
                }
                int lenHi = in.read();
                int lenLo = in.read();
                scanned += 2;
                if (lenHi == -1 || lenLo == -1) {
                    throw invalidDimensions("JPEG segment header is truncated.");
                }
                int segLen = (lenHi << 8) | lenLo;
                if (segLen < 2) {
                    throw invalidDimensions("JPEG segment length is invalid.");
                }
                if (isSofMarker(marker)) {
                    byte[] sof = readExact(in, 5);
                    if (sof == null) {
                        throw invalidDimensions("JPEG frame header is truncated.");
                    }
                    int ht = ((sof[1] & 0xFF) << 8) | (sof[2] & 0xFF);
                    int w = ((sof[3] & 0xFF) << 8) | (sof[4] & 0xFF);
                    return new Dimensions(w, ht);
                }
                long toSkip = segLen - 2L;
                scanned += toSkip;
                if (scanned > MAX_JPEG_METADATA_SCAN_BYTES) {
                    throw invalidDimensions("JPEG metadata exceeds the allowed scan limit.");
                }
                skipExact(in, toSkip);
            }
            throw invalidDimensions("JPEG metadata exceeds the allowed scan limit.");
        } catch (IOException ex) {
            throw invalidDimensions("JPEG header could not be validated.");
        }
    }

    private static boolean isSofMarker(int marker) {
        return (marker >= 0xC0 && marker <= 0xC3)
                || (marker >= 0xC5 && marker <= 0xC7)
                || (marker >= 0xC9 && marker <= 0xCB)
                || (marker >= 0xCD && marker <= 0xCF);
    }

    private static byte[] readUpTo(InputStream in, int max) {
        byte[] buf = new byte[max];
        int total = 0;
        try {
            while (total < max) {
                int n = in.read(buf, total, max - total);
                if (n == -1) {
                    break;
                }
                total += n;
            }
        } catch (IOException ex) {
            throw invalidDimensions("Image header could not be validated.");
        }
        byte[] out = new byte[total];
        System.arraycopy(buf, 0, out, 0, total);
        return out;
    }

    private static byte[] readExact(InputStream in, int count) throws IOException {
        byte[] buf = new byte[count];
        int total = 0;
        while (total < count) {
            int n = in.read(buf, total, count - total);
            if (n == -1) {
                return null;
            }
            total += n;
        }
        return buf;
    }

    private static void skipExact(InputStream in, long count) throws IOException {
        long remaining = count;
        byte[] scratch = new byte[4096];
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped > 0) {
                remaining -= skipped;
                continue;
            }
            int read = in.read(scratch, 0, (int) Math.min(scratch.length, remaining));
            if (read == -1) {
                throw invalidDimensions("JPEG segment is truncated.");
            }
            remaining -= read;
        }
    }

    private static long readUInt32BE(byte[] h, int off) {
        return ((long) (h[off] & 0xFF) << 24)
                | ((long) (h[off + 1] & 0xFF) << 16)
                | ((long) (h[off + 2] & 0xFF) << 8)
                | (h[off + 3] & 0xFFL);
    }

    private static long readUInt32LE(byte[] h, int off) {
        return (h[off] & 0xFFL)
                | ((long) (h[off + 1] & 0xFF) << 8)
                | ((long) (h[off + 2] & 0xFF) << 16)
                | ((long) (h[off + 3] & 0xFF) << 24);
    }

    private static int readUInt24LE(byte[] h, int off) {
        return (h[off] & 0xFF)
                | ((h[off + 1] & 0xFF) << 8)
                | ((h[off + 2] & 0xFF) << 16);
    }

    private static int readUInt16LE(byte[] h, int off) {
        return (h[off] & 0xFF) | ((h[off + 1] & 0xFF) << 8);
    }

    private static ApiException invalidDimensions(String detail) {
        return new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY,
                "invalid-image-dimensions",
                "Invalid Image Dimensions",
                detail,
                "IMAGE_DIMENSIONS_EXCEEDED");
    }
}

