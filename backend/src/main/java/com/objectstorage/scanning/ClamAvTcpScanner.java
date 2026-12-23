package com.objectstorage.scanning;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ClamAV {@code clamd} TCP {@code zINSTREAM} client.
 *
 * Security invariants:
 * - Zero full-file heap buffering (streams fixed 64 KiB length-prefixed chunks).
 * - Checks signature freshness before accepting any {@code CLEAN} verdict (fail closed on stale DBs).
 * - Never treats truncated, oversized, limit-exceeded, malformed, or skipped responses as {@code CLEAN}.
 * - Redacts raw socket/host details from public error strings.
 */
public class ClamAvTcpScanner implements MalwareScanner {

    private static final Logger log = LoggerFactory.getLogger(ClamAvTcpScanner.class);

    private static final byte[] CMD_PING = "zPING\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CMD_VERSION = "zVERSION\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CMD_INSTREAM = "zINSTREAM\0".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_REPLY_BYTES = 1024;

    // Example ClamAV reply: "ClamAV 1.5.5/28219/Tue Dec 22 18:33:11 2026"
    private static final Pattern VERSION_PATTERN = Pattern.compile(
            "^(ClamAV\\s+[0-9][0-9A-Za-z.\\-]*)/(\\d+)/(.+)$");
    private static final DateTimeFormatter CLAMAV_DATE_FORMAT = new DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern("EEE MMM ")
            .optionalStart().appendLiteral(' ').optionalEnd()
            .appendPattern("d HH:mm:ss yyyy")
            .toFormatter(Locale.ENGLISH);

    private final ScanProperties props;
    private final Clock clock;

    public ClamAvTcpScanner(ScanProperties props, Clock clock) {
        this.props = Objects.requireNonNull(props, "props must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public ScannerHealth checkHealth() {
        if (!props.enabled()) {
            return new ScannerHealth("DISABLED", "Malware scanning is disabled", null, null, null, null, null, false);
        }
        long t0 = System.nanoTime();
        try {
            String ping = sendSimpleCommand(CMD_PING, props.connectTimeoutMs());
            if (!"PONG".equals(ping)) {
                return new ScannerHealth("DOWN", "Scanner did not respond with PONG", elapsedMs(t0),
                        null, null, null, null, false);
            }
            String versionRaw = sendSimpleCommand(CMD_VERSION, props.connectTimeoutMs());
            long latencyMs = elapsedMs(t0);
            ParsedVersion pv = parseVersion(versionRaw);
            if (pv == null || pv.signatureDate() == null) {
                return new ScannerHealth("DEGRADED", "Scanner version or signature timestamp unavailable",
                        latencyMs, versionRaw, null, null, null, false);
            }
            long ageHours = Math.max(0L, Duration.between(pv.signatureDate(), clock.instant()).toHours());
            boolean fresh = Duration.between(pv.signatureDate(), clock.instant())
                    .compareTo(props.maxSignatureAge()) <= 0;
            if (!fresh) {
                return new ScannerHealth("DEGRADED",
                        "Malware signatures are stale (" + ageHours + "h old)",
                        latencyMs, pv.engineVersion(), pv.signatureVersion(),
                        pv.signatureDate(), ageHours, false);
            }
            return new ScannerHealth("UP", "ClamAV ready with fresh signatures",
                    latencyMs, pv.engineVersion(), pv.signatureVersion(),
                    pv.signatureDate(), ageHours, true);
        } catch (SocketTimeoutException ex) {
            return new ScannerHealth("DOWN", "Scanner health check timed out", elapsedMs(t0),
                    null, null, null, null, false);
        } catch (IOException ex) {
            return new ScannerHealth("DOWN", "Scanner unreachable", elapsedMs(t0),
                    null, null, null, null, false);
        }
    }

    @Override
    public ScanResult scan(InputStream inputStream, long expectedSizeBytes) {
        Objects.requireNonNull(inputStream, "inputStream must not be null");
        long t0 = System.nanoTime();
        if (expectedSizeBytes <= 0L) {
            return ScanResult.failure(ScanOutcome.INCONCLUSIVE_RESULT, "INCONCLUSIVE_RESULT",
                    null, null, 0L, elapsedMs(t0));
        }
        if (expectedSizeBytes > props.maxStreamBytes()) {
            return ScanResult.failure(ScanOutcome.SCAN_LIMIT_EXCEEDED, "SCAN_LIMIT_EXCEEDED",
                    null, null, 0L, elapsedMs(t0));
        }

        // Fail closed before scanning if scanner is unreachable or signatures are stale.
        ParsedVersion pv;
        try {
            String versionRaw = sendSimpleCommand(CMD_VERSION, props.connectTimeoutMs());
            pv = parseVersion(versionRaw);
        } catch (SocketTimeoutException ex) {
            return ScanResult.failure(ScanOutcome.SCAN_TIMEOUT, "SCAN_TIMEOUT",
                    null, null, 0L, elapsedMs(t0));
        } catch (IOException ex) {
            return ScanResult.failure(ScanOutcome.SCANNER_UNAVAILABLE, "SCANNER_UNAVAILABLE",
                    null, null, 0L, elapsedMs(t0));
        }

        if (pv == null || pv.signatureDate() == null) {
            return ScanResult.failure(ScanOutcome.SIGNATURES_STALE, "SIGNATURES_STALE",
                    pv != null ? pv.engineVersion() : null, null, 0L, elapsedMs(t0));
        }
        if (Duration.between(pv.signatureDate(), clock.instant()).compareTo(props.maxSignatureAge()) > 0) {
            return ScanResult.failure(ScanOutcome.SIGNATURES_STALE, "SIGNATURES_STALE",
                    pv.fullLabel(), pv.signatureDate(), 0L, elapsedMs(t0));
        }

        long bytesSent = 0L;
        try (Socket socket = openSocket(props.readTimeoutMs());
             OutputStream rawOut = socket.getOutputStream();
             DataOutputStream out = new DataOutputStream(rawOut);
             InputStream in = socket.getInputStream()) {

            out.write(CMD_INSTREAM);
            out.flush();

            byte[] buffer = new byte[props.chunkSizeBytes()];
            int read;
            while ((read = inputStream.read(buffer)) != -1) {
                bytesSent += read;
                if (bytesSent > props.maxStreamBytes() || bytesSent > expectedSizeBytes) {
                    return ScanResult.failure(ScanOutcome.SCAN_LIMIT_EXCEEDED, "SCAN_LIMIT_EXCEEDED",
                            pv.fullLabel(), pv.signatureDate(), bytesSent, elapsedMs(t0));
                }
                out.writeInt(read);
                out.write(buffer, 0, read);
            }
            // Terminate INSTREAM with zero-length frame.
            out.writeInt(0);
            out.flush();

            String reply = readNullTerminatedReply(in);
            return classifyReply(reply, pv, bytesSent, expectedSizeBytes, elapsedMs(t0));
        } catch (SocketTimeoutException ex) {
            log.warn("ClamAV scan timed out after {} ms (bytesSent={})", elapsedMs(t0), bytesSent);
            return ScanResult.failure(ScanOutcome.SCAN_TIMEOUT, "SCAN_TIMEOUT",
                    pv.fullLabel(), pv.signatureDate(), bytesSent, elapsedMs(t0));
        } catch (IOException ex) {
            log.warn("ClamAV scan I/O failure (type={}, bytesSent={})", ex.getClass().getSimpleName(), bytesSent);
            return ScanResult.failure(ScanOutcome.SCANNER_UNAVAILABLE, "SCANNER_UNAVAILABLE",
                    pv.fullLabel(), pv.signatureDate(), bytesSent, elapsedMs(t0));
        }
    }

    static ScanResult classifyReply(String rawReply,
                                    ParsedVersion pv,
                                    long bytesSent,
                                    long expectedSizeBytes,
                                    long durationMs) {
        String engineLabel = pv != null ? pv.fullLabel() : null;
        Instant sigDate = pv != null ? pv.signatureDate() : null;
        if (rawReply == null || rawReply.isBlank()) {
            return ScanResult.failure(ScanOutcome.INCONCLUSIVE_RESULT, "INCONCLUSIVE_RESULT",
                    engineLabel, sigDate, bytesSent, durationMs);
        }
        String reply = rawReply.trim();
        String lower = reply.toLowerCase(Locale.ROOT);

        // Check explicit limit exceeded conditions before anything else.
        if (lower.contains("size limit exceeded")
                || lower.contains("heuristics.limits.exceeded")
                || lower.contains("limits.exceeded")
                || lower.contains("maxsize")) {
            return ScanResult.failure(ScanOutcome.SCAN_LIMIT_EXCEEDED, "SCAN_LIMIT_EXCEEDED",
                    engineLabel, sigDate, bytesSent, durationMs);
        }

        if (reply.equals("stream: OK")) {
            // Never accept OK if fewer bytes than expected were actually scanned!
            if (bytesSent != expectedSizeBytes) {
                return ScanResult.failure(ScanOutcome.INCONCLUSIVE_RESULT, "INCONCLUSIVE_RESULT",
                        engineLabel, sigDate, bytesSent, durationMs);
            }
            return ScanResult.clean(engineLabel, sigDate, bytesSent, durationMs);
        }

        if (reply.startsWith("stream:") && reply.endsWith("FOUND")) {
            String threatRaw = reply.substring("stream:".length(), reply.length() - "FOUND".length()).trim();
            String safeThreat = threatRaw.replaceAll("[^A-Za-z0-9._\\-]", "");
            if (safeThreat.isEmpty()) {
                safeThreat = "UNKNOWN_SIGNATURE";
            }
            if (safeThreat.length() > 128) {
                safeThreat = safeThreat.substring(0, 128);
            }
            return ScanResult.infected(safeThreat, engineLabel, sigDate, bytesSent, durationMs);
        }

        return ScanResult.failure(ScanOutcome.INCONCLUSIVE_RESULT, "INCONCLUSIVE_RESULT",
                engineLabel, sigDate, bytesSent, durationMs);
    }

    record ParsedVersion(String engineVersion, String signatureVersion, Instant signatureDate) {
        String fullLabel() {
            return engineVersion + "/" + signatureVersion;
        }
    }

    static ParsedVersion parseVersion(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Matcher m = VERSION_PATTERN.matcher(raw.trim());
        if (!m.matches()) {
            return null;
        }
        String engine = m.group(1).trim();
        String sigVer = m.group(2).trim();
        String datePart = m.group(3).trim().replaceAll("\\s+", " ");
        Instant sigDate = null;
        try {
            LocalDateTime ldt = LocalDateTime.parse(datePart, CLAMAV_DATE_FORMAT);
            sigDate = ldt.toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException ignored) {
            sigDate = null;
        }
        return new ParsedVersion(engine, sigVer, sigDate);
    }

    private String sendSimpleCommand(byte[] command, int timeoutMs) throws IOException {
        try (Socket socket = openSocket(timeoutMs);
             OutputStream out = socket.getOutputStream();
             InputStream in = socket.getInputStream()) {
            out.write(command);
            out.flush();
            return readNullTerminatedReply(in);
        }
    }

    private Socket openSocket(int readTimeoutMs) throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(props.host(), props.port()), props.connectTimeoutMs());
        socket.setSoTimeout(readTimeoutMs);
        return socket;
    }

    private static String readNullTerminatedReply(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == 0 || b == '\n') {
                break;
            }
            if (out.size() >= MAX_REPLY_BYTES) {
                throw new IOException("Scanner reply exceeded safe maximum length");
            }
            out.write(b);
        }
        return out.toString(StandardCharsets.UTF_8).trim();
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
