package com.objectstorage.scanning;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link ClamAvTcpScanner} using a harmless local mock TCP socket
 * speaking the ClamAV zPING/zVERSION/zINSTREAM protocol. Never downloads real malware.
 */
class ClamAvTcpScannerTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-23T16:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
    private static final DateTimeFormatter CLAM_FMT =
            DateTimeFormatter.ofPattern("EEE MMM dd HH:mm:ss yyyy", Locale.ENGLISH).withZone(ZoneOffset.UTC);

    @Test
    void parsesVersionAndClassifiesRepliesConservatively() {
        var pv = ClamAvTcpScanner.parseVersion("ClamAV 1.5.5/28220/Tue Dec 22 18:33:11 2026");
        assertNotNull(pv);
        assertEquals("ClamAV 1.5.5", pv.engineVersion());
        assertEquals("28220", pv.signatureVersion());
        assertNotNull(pv.signatureDate());

        // Exact byte match -> CLEAN
        assertEquals(ScanOutcome.CLEAN,
                ClamAvTcpScanner.classifyReply("stream: OK", pv, 100, 100, 5).outcome());
        // Truncated scan -> INCONCLUSIVE_RESULT (never CLEAN!)
        assertEquals(ScanOutcome.INCONCLUSIVE_RESULT,
                ClamAvTcpScanner.classifyReply("stream: OK", pv, 50, 100, 5).outcome());
        // Threat signature -> INFECTED
        var inf = ClamAvTcpScanner.classifyReply("stream: Synthetic.Test-Signature FOUND", pv, 100, 100, 5);
        assertEquals(ScanOutcome.INFECTED, inf.outcome());
        assertEquals("Synthetic.Test-Signature", inf.threatName());
        // Limit exceeded -> SCAN_LIMIT_EXCEEDED (never CLEAN!)
        assertEquals(ScanOutcome.SCAN_LIMIT_EXCEEDED,
                ClamAvTcpScanner.classifyReply("INSTREAM size limit exceeded. ERROR", pv, 100, 100, 5).outcome());
        assertEquals(ScanOutcome.SCAN_LIMIT_EXCEEDED,
                ClamAvTcpScanner.classifyReply("stream: Heuristics.Limits.Exceeded.MaxFileSize FOUND", pv, 100, 100, 5).outcome());
        // Empty/unknown reply -> INCONCLUSIVE_RESULT
        assertEquals(ScanOutcome.INCONCLUSIVE_RESULT,
                ClamAvTcpScanner.classifyReply("", pv, 100, 100, 5).outcome());
    }

    @Test
    void streamsInstreamCleanInfectedStaleAndUnavailableOutcomes() throws Exception {
        String freshDate = CLAM_FMT.format(FIXED_NOW.minusSeconds(3600));
        String staleDate = CLAM_FMT.format(FIXED_NOW.minusSeconds(100 * 3600L));
        AtomicReference<String> versionReply = new AtomicReference<>("ClamAV 1.5.5/28220/" + freshDate);
        AtomicReference<String> scanReply = new AtomicReference<>("stream: OK");
        AtomicReference<Integer> receivedBytes = new AtomicReference<>(0);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (ServerSocket server = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            int port = server.getLocalPort();
            pool.submit(() -> {
                while (!server.isClosed()) {
                    try (Socket s = server.accept()) {
                        DataInputStream in = new DataInputStream(s.getInputStream());
                        OutputStream out = s.getOutputStream();
                        StringBuilder cmd = new StringBuilder();
                        int b;
                        while ((b = in.read()) != -1 && b != 0) {
                            cmd.append((char) b);
                        }
                        String c = cmd.toString();
                        if ("zPING".equals(c)) {
                            out.write("PONG\0".getBytes(StandardCharsets.US_ASCII));
                        } else if ("zVERSION".equals(c)) {
                            out.write((versionReply.get() + "\0").getBytes(StandardCharsets.US_ASCII));
                        } else if ("zINSTREAM".equals(c)) {
                            int total = 0;
                            while (true) {
                                int len = in.readInt();
                                if (len == 0) break;
                                byte[] buf = new byte[len];
                                in.readFully(buf);
                                total += len;
                            }
                            receivedBytes.set(total);
                            out.write((scanReply.get() + "\0").getBytes(StandardCharsets.US_ASCII));
                        }
                        out.flush();
                    } catch (IOException ignored) {
                        return;
                    }
                }
            });

            ScanProperties props = new ScanProperties(true, "127.0.0.1", port, 2000, 2000,
                    1024 * 1024L, 72L, 4096, false, 3000L, 2, 180L, 5L, 300L, 3);
            ClamAvTcpScanner scanner = new ClamAvTcpScanner(props, FIXED_CLOCK);

            // 1. Fresh health check
            ScannerHealth hFresh = scanner.checkHealth();
            assertEquals("UP", hFresh.status());
            assertTrue(hFresh.signaturesFresh());

            // 2. Clean stream scan
            byte[] payload = "Harmless OBSTRIX clean scan payload".getBytes(StandardCharsets.UTF_8);
            ScanResult cleanRes = scanner.scan(new ByteArrayInputStream(payload), payload.length);
            assertEquals(ScanOutcome.CLEAN, cleanRes.outcome());
            assertEquals(payload.length, receivedBytes.get());
            assertEquals("ClamAV 1.5.5/28220", cleanRes.engineVersion());

            // 3. Infected mock reply
            scanReply.set("stream: Harmless.Mock-Threat FOUND");
            ScanResult infRes = scanner.scan(new ByteArrayInputStream(payload), payload.length);
            assertEquals(ScanOutcome.INFECTED, infRes.outcome());
            assertEquals("Harmless.Mock-Threat", infRes.threatName());

            // 4. Stale signature DB fails closed BEFORE accepting CLEAN!
            versionReply.set("ClamAV 1.5.5/27000/" + staleDate);
            scanReply.set("stream: OK");
            ScannerHealth hStale = scanner.checkHealth();
            assertEquals("DEGRADED", hStale.status());
            assertFalse(hStale.signaturesFresh());
            ScanResult staleRes = scanner.scan(new ByteArrayInputStream(payload), payload.length);
            assertEquals(ScanOutcome.SIGNATURES_STALE, staleRes.outcome());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void unreachableScannerFailsClosed() {
        ScanProperties props = new ScanProperties(true, "127.0.0.1", 1, 500, 500,
                1024 * 1024L, 72L, 4096, false, 3000L, 2, 180L, 5L, 300L, 3);
        ClamAvTcpScanner scanner = new ClamAvTcpScanner(props, FIXED_CLOCK);

        ScannerHealth health = scanner.checkHealth();
        assertEquals("DOWN", health.status());

        byte[] payload = "harmless".getBytes(StandardCharsets.UTF_8);
        ScanResult res = scanner.scan(new ByteArrayInputStream(payload), payload.length);
        assertEquals(ScanOutcome.SCANNER_UNAVAILABLE, res.outcome());
    }
}
