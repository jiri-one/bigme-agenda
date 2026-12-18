package one.jiri.bigmeagenda;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class AgendaSnapshot {
    public final Instant fetchedAt;
    public final Instant coverageEnd;
    public final List<AgendaEvent> events;
    public final int skipped;
    final ZoneId zone;
    final String source;

    public AgendaSnapshot(Instant fetchedAt, Instant coverageEnd, List<AgendaEvent> events) {
        this(fetchedAt, coverageEnd, events, 0);
    }

    public AgendaSnapshot(Instant fetchedAt, Instant coverageEnd, List<AgendaEvent> events, int skipped) {
        this(fetchedAt, coverageEnd, events, skipped, null);
    }

    AgendaSnapshot(Instant fetchedAt, Instant coverageEnd, List<AgendaEvent> events, int skipped, ZoneId zone) {
        this(fetchedAt, coverageEnd, events, skipped, zone, null);
    }

    AgendaSnapshot(Instant fetchedAt, Instant coverageEnd, List<AgendaEvent> events, int skipped, ZoneId zone, String source) {
        this.fetchedAt = fetchedAt;
        this.coverageEnd = coverageEnd;
        this.events = Collections.unmodifiableList(new ArrayList<>(events));
        this.skipped = skipped;
        this.zone = zone;
        this.source = source;
    }

    boolean matchesZone(ZoneId current) { return zone == null || zone.equals(current); }
}
