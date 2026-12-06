package mk.ripp.catalogue;

import com.fasterxml.jackson.databind.ObjectMapper;
import mk.ripp.model.RipMetadata;
import mk.ripp.stores.RipStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class CataloguePublisher implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(CataloguePublisher.class);
    private static final int BATCH_SIZE = 25;
    private static final int MAX_EVENT_BYTES = 16 * 1024 * 1024;
    private static final int MAX_RETRY_SECONDS = 60;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final String TRACKER_ID_HEADER = "X-Ripp-Tracker-Id";

    private final CatalogueSettings settings;
    private final RipStore rips;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Thread worker = Thread.ofPlatform().daemon().name("catalogue-publisher").unstarted(this::run);

    // The rows themselves are the durable queue. A restart replays them from the beginning.
    private long cursor;
    private long replayThrough;
    private boolean registered;
    private boolean replayAfterRecovery;
    private int retrySeconds = 1;

    public CataloguePublisher(CatalogueSettings settings, RipStore rips) {
        this.settings = settings;
        this.rips = rips;
    }

    public void start() {
        worker.start();
    }

    @Override
    public void close() {
        worker.interrupt();
        http.shutdownNow();
        try {
            worker.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void run() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                long delay;
                try {
                    delay = synchronizeBatch();
                } catch (IOException | RuntimeException e) {
                    delay = backoff();
                    LOG.warn("Catalogue synchronization failed, retrying in {} seconds: {}", delay, e.toString());
                }
                Thread.sleep(Duration.ofSeconds(delay));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private long synchronizeBatch() throws IOException, InterruptedException {
        if (!registered) {
            var response = send(request("api/tracker/register").POST(HttpRequest.BodyPublishers.noBody()).build());
            if (response.statusCode() != 204) {
                return retry("Tracker registration returned HTTP " + response.statusCode(), response);
            }
            registered = true;
        }

        List<RipStore.Registration> batch = rips.registrationsAfter(cursor, BATCH_SIZE);
        for (RipStore.Registration registration : batch) {
            RipMetadata rip = rips.find(registration.ripId()).orElseThrow();
            long delay = deliver(rip);
            if (delay > 0) {
                return delay;
            }
            boolean replay = replayAfterRecovery && cursor != 0 && cursor >= replayThrough;
            replayAfterRecovery = false;
            if (replay) {
                // Finish retrying the pending event before checking previously delivered rows.
                replayThrough = registration.rowId();
                cursor = 0;
                retrySeconds = 1;
                return 0;
            }
            cursor = registration.rowId();
            retrySeconds = 1;
        }
        if (batch.isEmpty()) {
            retrySeconds = 1;
        }
        return batch.size() == BATCH_SIZE ? 0 : 1;
    }

    private long deliver(RipMetadata rip) throws IOException, InterruptedException {
        // Each Base64 SHA-256 digest needs 44 bytes plus quotes and a separator.
        if ((long) rip.totalChunks() * 47 > MAX_EVENT_BYTES) {
            return skip(rip, "event exceeds the catalogue's 16 MiB limit");
        }
        byte[] body = json.writeValueAsBytes(new RipEvent(
                "rip.registered", rip.id(), rip.fileName(), rip.fileSize(), rip.chunkSize(),
                rip.totalChunks(), rip.chunkHashes()
        ));
        if (body.length > MAX_EVENT_BYTES) {
            return skip(rip, "event exceeds the catalogue's 16 MiB limit");
        }

        String timestamp = Long.toString(Instant.now().getEpochSecond());
        var response = send(request("api/tracker/events")
                .header("Content-Type", "application/json")
                .header("X-Ripp-Timestamp", timestamp)
                .header("X-Ripp-Signature", sign(timestamp, body))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build());

        int status = response.statusCode();
        return switch (status) {
            case 200, 201 -> 0;
            case 400, 413, 415 -> skip(rip, "catalogue rejected the event with HTTP " + status);
            case 409 -> handleConflict(rip, response);
            default -> retry("Catalogue delivery for rip " + rip.id() + " returned HTTP " + status, response);
        };
    }

    private long handleConflict(RipMetadata rip, HttpResponse<byte[]> response) throws IOException {
        var error = json.readTree(response.body());
        String code = error == null ? "" : error.path("code").asText();
        return switch (code) {
            case "tracker_not_registered" -> {
                registered = false;
                // The catalogue may have lost its database. Replay earlier rows after registering.
                cursor = 0;
                replayThrough = 0;
                replayAfterRecovery = false;
                yield retry("Catalogue requested tracker registration", response);
            }
            case "rip_metadata_conflict" -> skip(rip, "catalogue already has different metadata for this rip");
            default -> retry("Catalogue delivery for rip " + rip.id() + " returned an unknown HTTP 409", response);
        };
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(settings.baseUrl().resolve(path))
                .timeout(REQUEST_TIMEOUT)
                .header(TRACKER_ID_HEADER, settings.trackerId());
    }

    private HttpResponse<byte[]> send(HttpRequest request) throws IOException, InterruptedException {
        var response = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            return response.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            replayAfterRecovery = true;
            throw new IOException("Catalogue HTTP request failed: " + e.getCause(), e.getCause());
        } catch (TimeoutException e) {
            response.cancel(true);
            replayAfterRecovery = true;
            throw new IOException("Catalogue HTTP request timed out", e);
        } catch (InterruptedException e) {
            response.cancel(true);
            throw e;
        }
    }

    private String sign(String timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance(CatalogueSettings.SIGNATURE_ALGORITHM);
            mac.init(settings.signingKey());
            mac.update((timestamp + "\n" + settings.trackerId() + "\n").getBytes(StandardCharsets.UTF_8));
            return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not sign catalogue event", e);
        }
    }

    private long retry(String message, HttpResponse<?> response) {
        if (response.statusCode() >= 500) {
            replayAfterRecovery = true;
        }
        long delay = backoff();
        try {
            long retryAfter = Long.parseLong(response.headers().firstValue("Retry-After").orElse(""));
            delay = Math.max(delay, retryAfter);
        } catch (NumberFormatException ignored) {
            // Use exponential backoff when the catalogue gives no delay in seconds.
        }
        LOG.warn("{}, retrying in {} seconds", message, delay);
        return delay;
    }

    private int backoff() {
        int delay = retrySeconds;
        retrySeconds = Math.min(retrySeconds * 2, MAX_RETRY_SECONDS);
        return delay;
    }

    private static long skip(RipMetadata rip, String reason) {
        LOG.warn("Skipping catalogue delivery for rip {}: {}", rip.id(), reason);
        return 0;
    }

    private record RipEvent(String type, UUID ripId, String fileName, long fileSize,
                            int chunkSize, int chunkCount, List<byte[]> chunkHashes) {}
}
