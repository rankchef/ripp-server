package mk.ripp.stores;

import mk.ripp.model.SeederId;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

public final class SeedStore {
    public static final Duration TTL = Duration.ofHours(1);
    public record Peer(UUID id, boolean complete, int version) {}
    private record Registration(Set<UUID> rips, Instant expiresAt) {}

    private final Clock clock;
    private final Map<SeederId, Registration> registrations = new HashMap<>();
    private final Map<UUID, Map<SeederId, Peer>> byRip = new HashMap<>();

    public SeedStore() {
        this(Clock.systemUTC());
    }

    SeedStore(Clock clock) {
        this.clock = clock;
    }

    public void announce(SeederId id, List<UUID> rips) {
        replace(id, Set.copyOf(rips), Set.of(), 1);
    }

    public void swarm(SeederId id, Set<UUID> complete, Set<UUID> partial) {
        replace(id, complete, partial, 2);
    }

    private synchronized void replace(SeederId id, Set<UUID> complete, Set<UUID> partial, int version) {
        if (!Collections.disjoint(complete, partial)) throw new IllegalArgumentException("Conflicting peer roles");
        Set<UUID> all = new HashSet<>(complete);
        all.addAll(partial);
        expire();
        remove(id);
        registrations.put(id, new Registration(all, clock.instant().plus(TTL)));
        for (var rip : all) {
            byRip.computeIfAbsent(rip, ignored -> new HashMap<>())
                    .put(id, new Peer(id.value(), complete.contains(rip), version));
        }
    }

    public synchronized Map<UUID, Integer> counts() {
        expire();
        Map<UUID, Integer> counts = new HashMap<>();
        byRip.forEach((rip, peers) -> {
            int count = (int) peers.values().stream().filter(Peer::complete).count();
            if (count > 0) counts.put(rip, count);
        });
        return counts;
    }

    public synchronized List<SeederId> seeders(UUID ripId) {
        return peers(ripId).stream().filter(Peer::complete).map(p -> new SeederId(p.id())).toList();
    }

    public synchronized List<Peer> peers(UUID ripId) {
        expire();
        return List.copyOf(byRip.getOrDefault(ripId, Map.of()).values());
    }

    public synchronized boolean available(UUID ripId, SeederId id) {
        expire();
        return byRip.getOrDefault(ripId, Map.of()).containsKey(id);
    }

    public synchronized void remove(SeederId id) {
        var registration = registrations.remove(id);
        if (registration == null) return;
        for (UUID rip : registration.rips()) {
            var peers = byRip.get(rip);
            peers.remove(id);
            if (peers.isEmpty()) byRip.remove(rip);
        }
    }

    private void expire() {
        var now = clock.instant();
        registrations.entrySet().stream().filter(e -> !e.getValue().expiresAt().isAfter(now))
                .map(Map.Entry::getKey).toList().forEach(this::remove);
    }
}
