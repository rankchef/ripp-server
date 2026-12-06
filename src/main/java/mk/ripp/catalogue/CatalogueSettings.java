package mk.ripp.catalogue;

import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

public record CatalogueSettings(URI baseUrl, String trackerId, SecretKeySpec signingKey) {
    private static final String URL = "RIPP_CATALOGUE_URL";
    private static final String ID = "RIPP_CATALOGUE_TRACKER_ID";
    private static final String KEY = "RIPP_CATALOGUE_SIGNING_KEY";
    static final String SIGNATURE_ALGORITHM = "HmacSHA256";

    public static Optional<CatalogueSettings> fromEnvironment(Map<String, String> env) {
        if (!env.containsKey(URL) && !env.containsKey(ID) && !env.containsKey(KEY)) {
            return Optional.empty();
        }

        String trackerId = env.get(ID);
        if (trackerId == null || !trackerId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException(ID + " must contain 1 to 64 ASCII letters, digits, underscores or hyphens");
        }
        String key = env.get(KEY);
        if (key == null || key.isBlank() || !StandardCharsets.UTF_8.newEncoder().canEncode(key)
                || key.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException(KEY + " must be at least 32 UTF-8 bytes");
        }
        URI baseUrl = parseUrl(env.getOrDefault(URL, ""));
        var signingKey = new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), SIGNATURE_ALGORITHM);
        return Optional.of(new CatalogueSettings(baseUrl, trackerId, signingKey));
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
        throw new IllegalArgumentException(URL + " must be an absolute HTTP(S) URL without credentials, query or fragment");
    }
}
