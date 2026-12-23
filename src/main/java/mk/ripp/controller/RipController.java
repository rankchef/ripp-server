package mk.ripp.controller;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.javalin.http.NotFoundResponse;
import mk.ripp.model.SeederId;
import mk.ripp.stores.RipStore;
import io.javalin.http.BadRequestResponse;
import io.javalin.http.Context;
import mk.ripp.stores.SeedStore;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

public class RipController {
    private static final int MAX_FILE_NAME_LENGTH = 255;
    private static final int MAX_RIP_NAME_LENGTH = 120;
    private static final int LATEST_LIMIT = 10;
    private static final Pattern SEPARATORS = Pattern.compile("[^\\p{L}\\p{N}\\p{M}]+");
    private final RipStore rips;
    private final SeedStore seeds;

    public RipController(RipStore rips, SeedStore seeds) {
        this.rips = rips;
        this.seeds = seeds;
    }

    public void create(Context ctx){
        CreateRip body = readBody(ctx);
        String fileName = fileName(body.fileName());
        String ripName = ripName(body.ripName());
        int chunkSize = chunkSize(body.chunkSize());
        long fileSize = fileSize(body.fileSize());
        List<byte[]> hashes = hashes(body.chunkHashes(), fileSize, chunkSize);
        var rip = rips.publish(fileName, fileSize, chunkSize, hashes, ripName);
        ctx.status(201).json(rip);
    }

    public void list(Context ctx) {
        ctx.json(rips.latest(LATEST_LIMIT));
    }

    public record Result(UUID ripId, String fileName, long fileSize, int chunkSize, int chunkCount, int seederCount,
                         @JsonInclude(JsonInclude.Include.NON_NULL) String ripName) {}

    private static String normalize(String value) {
        String folded = Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return SEPARATORS.matcher(folded).replaceAll(" ").strip();
    }

    public void search(Context ctx) {
        String q = ctx.queryParam("q");
        if (q == null || q.length() > 256 || normalize(q).isEmpty()) {
            throw new BadRequestResponse("Enter a rip name, filename or UUID up to 256 characters");
        }
        q = q.strip();
        UUID id = q.matches("(?i)[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}") ? UUID.fromString(q) : null;
        var terms = normalize(q).split(" ");
        var counts = seeds.counts();
        ctx.json(rips.summaries(id).stream().filter(rip -> {
            if (id != null) return true;
            String fileName = normalize(rip.fileName());
            String ripName = rip.ripName() == null ? "" : normalize(rip.ripName());
            return Arrays.stream(terms).allMatch(term -> fileName.contains(term) || ripName.contains(term));
        }).map(rip -> new Result(rip.id(), rip.fileName(), rip.fileSize(), rip.chunkSize(),
                rip.totalChunks(), counts.getOrDefault(rip.id(), 0), rip.ripName()))
          .sorted(Comparator.comparingInt(Result::seederCount).reversed()
                  .thenComparing(Result::fileName).thenComparing(row -> row.ripId().toString()))
          .limit(25).toList());
    }

    public void get(Context ctx) {
        UUID id = ctx.pathParamAsClass("id", UUID.class).get();
        ctx.json(rips.find(id).orElseThrow(() -> new NotFoundResponse("Rip not found: " + id)));
    }

    public void peers(Context ctx) {
        UUID id = ctx.pathParamAsClass("id", UUID.class).get();
        if (rips.find(id).isEmpty()) throw new NotFoundResponse("Rip not found: " + id);
        ctx.json(seeds.peers(id));
    }

    public void seeders(Context ctx) {
        UUID id = ctx.pathParamAsClass("id", UUID.class).get();
        if (rips.find(id).isEmpty()) {
            throw new NotFoundResponse("Rip not found: " + id);
        }
        ctx.json(seeds.seeders(id).stream().map(SeederId::value).toList());
    }

    private static CreateRip readBody(Context ctx) {
        try {
            CreateRip body = ctx.bodyAsClass(CreateRip.class);
            if (body == null) {
                throw new BadRequestResponse("Request body is required");
            }
            return body;
        } catch (BadRequestResponse e) {
            throw e;
        } catch (Exception e) {
            throw new BadRequestResponse("Request body must be valid JSON");
        }
    }

    private static String fileName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            throw new BadRequestResponse("fileName is required");
        }
        String trimmed = fileName.trim();
        if (trimmed.length() > MAX_FILE_NAME_LENGTH) {
            throw new BadRequestResponse("fileName must be at most " + MAX_FILE_NAME_LENGTH + " characters");
        }
        return trimmed;
    }

    private static long fileSize(long fileSize) {
        if (fileSize < 0) {
            throw new BadRequestResponse("fileSize must be >= 0");
        }
        return fileSize;
    }

    private static String ripName(String value) {
        if (value == null || value.isBlank()) return null;
        String trimmed = value.strip();
        if (trimmed.codePointCount(0, trimmed.length()) > MAX_RIP_NAME_LENGTH
                || trimmed.codePoints().anyMatch(Character::isISOControl)) {
            throw new BadRequestResponse("Rip name must be a single line of up to 120 characters");
        }
        return trimmed;
    }

    private static int chunkSize(int chunkSize) {
        if (chunkSize <= 0) {
            throw new BadRequestResponse("chunkSize must be positive");
        }
        return chunkSize;
    }

    private static List<byte[]> hashes(List<byte[]> hashes, long fileSize, int chunkSize) {
        if (hashes == null) {
            throw new BadRequestResponse("chunkHashes is required");
        }
        long expected = fileSize == 0 ? 0 : Math.ceilDiv(fileSize, chunkSize);
        if (expected > Integer.MAX_VALUE || hashes.size() != expected) {
            throw new BadRequestResponse("chunkHashes must contain " + expected + " hashes");
        }
        for (int i = 0; i < hashes.size(); i++) {
            byte[] hash = hashes.get(i);
            if (hash == null || hash.length != RipStore.HASH_LENGTH) {
                throw new BadRequestResponse("chunkHashes[" + i + "] must be " + RipStore.HASH_LENGTH + " bytes");
            }
        }
        return List.copyOf(hashes);
    }

    public record CreateRip(String fileName, long fileSize, int chunkSize, List<byte[]> chunkHashes, String ripName) {}
}
