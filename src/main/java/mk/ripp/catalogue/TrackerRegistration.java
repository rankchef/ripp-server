package mk.ripp.catalogue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.http.Context;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

public final class TrackerRegistration implements AutoCloseable {
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private final CatalogueSettings settings;
    private final ObjectMapper json = new ObjectMapper();
    private volatile String pending;

    public TrackerRegistration(CatalogueSettings settings) {
        this.settings = settings;
    }

    public void start() {
        timer.scheduleWithFixedDelay(this::register, 0, 60, TimeUnit.SECONDS);
    }

    public void proof(Context ctx) {
        String value = pending;
        ctx.header("Cache-Control", "no-store");
        if (value == null) ctx.status(404);
        else ctx.result(value);
    }

    private void register() {
        try {
            pending = UUID.randomUUID().toString();
            var body = Map.of("baseUrl", settings.advertised().toASCIIString(), "proof", pending);
            var request = HttpRequest.newBuilder(settings.baseUrl().resolve("api/tracker/register"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
            var response = client.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() != 200) {
                System.err.println("Tracker registration returned HTTP " + response.statusCode());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            System.err.println("Catalogue registration failed. Retrying in one minute.");
        } finally {
            pending = null;
        }
    }

    public void close() {
        timer.shutdownNow();
        client.shutdownNow();
    }
}
