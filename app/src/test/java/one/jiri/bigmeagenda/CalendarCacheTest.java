package one.jiri.bigmeagenda;

import static org.junit.Assert.*;

import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.Test;

public class CalendarCacheTest {
    @Test public void roundTripsValidatorsAndRawUtf8AndBindsCacheToCollectionAndUser() throws Exception {
        CalendarConfig config = new CalendarConfig("https://example.test/calendar/", "user", "synthetic");
        String raw = "Příliš žluťoučký\r\n".repeat(5000);
        for (String ctag : new String[]{"tag", null}) {
            CalendarCache cache = new CalendarCache(ctag, Map.of("/calendar/event.ics", new CalendarCache.Resource("W/\"4\"", raw)));
            byte[] bytes = cache.encode(config);
            assertEquals(cache, CalendarCache.decode(config, bytes));
            assertEquals(cache, CalendarCache.decode(new CalendarConfig(config.url, config.user, "changed"), bytes));
            assertNull(CalendarCache.decode(new CalendarConfig(config.url, "different", "synthetic"), bytes));
            assertNull(CalendarCache.decode(new CalendarConfig("https://example.test/other/", config.user, "synthetic"), bytes));
            assertThrows(IOException.class, () -> CalendarCache.decode(config, Arrays.copyOf(bytes, bytes.length - 1)));
        }
    }

    @Test public void oversizedRawArchiveFailsBeforeEncodingOrDecoding() throws Exception {
        CalendarConfig config = new CalendarConfig("https://example.test/calendar/", "user", "synthetic");
        String raw = "x".repeat(CalDavClient.MAX_BYTES / 2);
        Map<String, CalendarCache.Resource> resources = new LinkedHashMap<>();
        for (int index = 0; index < CalendarCache.MAX_BYTES / raw.length(); index++) {
            resources.put("/calendar/" + index + ".ics", new CalendarCache.Resource("\"1\"", raw));
        }
        CalendarCache cache = new CalendarCache("tag", resources);
        assertEquals(AgendaException.Reason.SIZE,
                assertThrows(AgendaException.class, () -> cache.encode(config)).reason);
        assertEquals(AgendaException.Reason.SIZE,
                assertThrows(AgendaException.class, () -> CalendarCache.decode(config, new byte[CalendarCache.MAX_BYTES + 1])).reason);
    }
}
