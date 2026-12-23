package mk.ripp.stores;

import mk.ripp.model.SeederId;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class SeedStoreTest {
    @Test void snapshotsAndExpiry() {
        var clock = new Clock() {
            Instant now = Instant.EPOCH;
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
            public Instant instant() { return now; }
        };
        var s = new SeedStore(clock);
        var a = UUID.randomUUID();
        var b = UUID.randomUUID();
        var p = new SeederId(UUID.randomUUID());
        var legacy = new SeederId(UUID.randomUUID());
        s.announce(legacy, List.of(b));
        s.swarm(p, Set.of(a), Set.of(b));
        assertEquals(Map.of(a,1,b,1), s.counts());
        assertEquals(List.of(legacy), s.seeders(b));
        assertEquals(2, s.peers(b).size());
        assertTrue(s.available(b,p));
        assertThrows(IllegalArgumentException.class, () -> s.swarm(p, Set.of(b), Set.of(b)));
        assertTrue(s.available(a,p));
        s.swarm(p, Set.of(b), Set.of());
        assertFalse(s.available(a,p));
        assertEquals(Map.of(b,2), s.counts());
        s.remove(legacy);
        assertEquals(List.of(p), s.seeders(b));
        s.swarm(p, Set.of(b), Set.of(a));
        clock.now = clock.now.plus(SeedStore.TTL);
        assertTrue(s.counts().isEmpty());
        assertTrue(s.peers(a).isEmpty());
        assertTrue(s.peers(b).isEmpty());
    }
}
