package mk.ripp;

import io.javalin.Javalin;
import mk.ripp.catalogue.TrackerRegistration;
import mk.ripp.catalogue.CatalogueSettings;
import mk.ripp.config.DemoEnvironment;
import mk.ripp.controller.RipController;
import mk.ripp.stores.RipStore;
import mk.ripp.stores.SeedStore;
import mk.ripp.ws.TrackerSocket;
import java.nio.file.Path;
import java.util.UUID;

public class Main {
    public static void main(String[] args) {
        var env = DemoEnvironment.load();
        var catalogueSettings = CatalogueSettings.fromEnvironment(env);
        int port = Integer.parseInt(env.getOrDefault("RIPP_TRACKER_PORT", "7070"));
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("RIPP_TRACKER_PORT must be between 1 and 65535");
        }
        String bindHost = env.get("RIPP_TRACKER_BIND_HOST");
        RipStore rips = new RipStore(Path.of("data", "ripp.db"));
        SeedStore seeds = new SeedStore();
        RipController ripController = new RipController(rips, seeds);
        TrackerSocket trackerSocket = new TrackerSocket(rips, seeds);
        TrackerRegistration catalogue = catalogueSettings.map(TrackerRegistration::new)
                .orElse(null);

        var app = Javalin.create(config -> {
            if (catalogue != null) {
                config.routes.get("/api/registration/proof", catalogue::proof);
            }
            config.routes.post("/rips/create", ripController::create);
            config.routes.get("/rips", ripController::list);
            config.routes.get("/rips/search", ripController::search);
            config.routes.get("/rips/{id}", ripController::get);
            config.routes.get("/rips/{id}/seeders", ripController::seeders);
            config.routes.get("/rips/{id}/peers", ripController::peers);
            config.routes.ws("/ws", trackerSocket::configure);
            config.events.serverStarted(() -> {
                if (catalogue != null) {
                    catalogue.start();
                }
            });
            config.events.serverStopping(() -> {
                if (catalogue != null) {
                    catalogue.close();
                }
                rips.close();
            });
            config.validation.register(UUID.class, UUID::fromString);
        });
        if (bindHost == null || bindHost.isBlank()) {
            app.start(port);
        } else {
            app.start(bindHost.strip(), port);
        }
    }
}
