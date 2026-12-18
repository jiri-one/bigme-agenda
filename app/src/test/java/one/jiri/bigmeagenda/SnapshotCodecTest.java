package one.jiri.bigmeagenda;

import static org.junit.Assert.*;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

public class SnapshotCodecTest {
    private final CalendarConfig config;

    public SnapshotCodecTest() throws Exception {
        config = new CalendarConfig("https://example.test/calendar/", "synthetic", "password");
    }

    @Test public void roundTripsDatesFloatingAndUtcWithExpansionZoneAndAccount() throws Exception {
        ZoneId zone = ZoneId.of("Europe/Prague");
        AgendaSnapshot snapshot = new AgendaSnapshot(Instant.EPOCH, Instant.EPOCH.plusSeconds(1234), List.of(
                new AgendaEvent("ž", "Příliš žluťoučký", EventTime.date(LocalDate.of(2026,11,3)), EventTime.date(LocalDate.of(2026,11,4))),
                new AgendaEvent("f", "Plovoucí", EventTime.floating(LocalDateTime.of(2026,11,3,9,0)), EventTime.floating(LocalDateTime.of(2026,11,3,10,0))),
                new AgendaEvent("u", "UTC", EventTime.at(Instant.EPOCH), EventTime.at(Instant.EPOCH.plusSeconds(60)))), 3, zone, "digest");
        byte[] encoded = SnapshotCodec.encode(config, snapshot);
        CalendarConfig newPassword = new CalendarConfig(config.url, config.user, "new-password");
        AgendaSnapshot restored = SnapshotCodec.decode(newPassword, encoded);
        assertEquals(snapshot.coverageEnd, restored.coverageEnd);
        assertEquals(zone, restored.zone);
        assertEquals("digest", restored.source);
        assertEquals(3, restored.skipped);
        for (int i=0;i<3;i++) {
            assertEquals(snapshot.events.get(i).title, restored.events.get(i).title);
            assertEquals(snapshot.events.get(i).start.kind, restored.events.get(i).start.kind);
            assertEquals(snapshot.events.get(i).start.value, restored.events.get(i).start.value);
            assertEquals(snapshot.events.get(i).end.value, restored.events.get(i).end.value);
        }
        assertNull(SnapshotCodec.decode(new CalendarConfig(config.url, "other", "password"), encoded));
        assertNull(SnapshotCodec.decode(new CalendarConfig("https://example.test/other/", config.user, "password"), encoded));
    }
    @Test public void readsVersionThreeWithoutTheExpansionSource() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(3); out.writeUTF(config.url); out.writeUTF(config.user); out.writeUTF("Europe/Prague");
            out.writeLong(7000); out.writeLong(8000); out.writeInt(0); out.writeInt(0);
        }
        AgendaSnapshot restored = SnapshotCodec.decode(config, bytes.toByteArray());
        assertEquals(ZoneId.of("Europe/Prague"), restored.zone);
        assertEquals(Instant.ofEpochMilli(8000), restored.coverageEnd);
        assertNull(restored.source);
        assertNull(SnapshotCodec.decode(config, SnapshotCodec.encode(config, restored)).source);
    }
    @Test public void rejectsLegacySnapshotsWithoutAnAccountBinding() throws Exception {
        byte[] versionOne = ByteBuffer.allocate(24).putInt(1).putLong(7000).putLong(8000).putInt(0).array();
        byte[] versionTwo = ByteBuffer.allocate(28).putInt(2).putLong(7000).putLong(8000).putInt(0).putInt(0).array();
        assertNull(SnapshotCodec.decode(config, versionOne));
        assertNull(SnapshotCodec.decode(config, versionTwo));
    }

    @Test public void rejectsTruncatedAndUnknownCache() throws Exception {
        byte[] encoded = SnapshotCodec.encode(config, new AgendaSnapshot(Instant.EPOCH, Instant.EPOCH, List.of(), 0, ZoneId.of("UTC")));
        assertThrows(IOException.class, () -> SnapshotCodec.decode(config, Arrays.copyOf(encoded, 8)));
        encoded[3] = 99;
        assertThrows(IOException.class, () -> SnapshotCodec.decode(config, encoded));
    }
}
