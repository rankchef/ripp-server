package mk.ripp.catalogue;

import java.net.URI;
import java.util.Map;
import java.util.Optional;

public record CatalogueSettings(URI baseUrl, URI advertised) {
    private static final String URL = "RIPP_CATALOGUE_URL";
    private static final String PUBLIC = "RIPP_TRACKER_PUBLIC_BASE_URL";

    public static Optional<CatalogueSettings> fromEnvironment(Map<String, String> env) {
        if (!env.containsKey(URL) && !env.containsKey(PUBLIC)) return Optional.empty();
        return Optional.of(new CatalogueSettings(parseUrl(env.getOrDefault(URL, "")),
                parseUrl(env.getOrDefault(PUBLIC, ""))));
    }

    private static URI parseUrl(String value) {
        try {
            URI url = URI.create(value);
            if (("http".equalsIgnoreCase(url.getScheme()) || "https".equalsIgnoreCase(url.getScheme()))
                    && url.getHost() != null && url.getPort() != 0 && url.getPort() <= 65535
                    && url.getUserInfo() == null && url.getQuery() == null && url.getFragment() == null) {
                return value.endsWith("/") ? url : URI.create(value + "/");
            }
        } catch (IllegalArgumentException ignored) {
            // Report the setting without exposing its value.
        }
        throw new IllegalArgumentException("Catalogue and tracker addresses must be an absolute HTTP(S) URL without credentials, query or fragment");
    }
}
