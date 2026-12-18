package one.jiri.bigmeagenda;

import static org.junit.Assert.*;
import android.content.Context;
import java.lang.reflect.Field;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE, shadows = {AgendaRepositoryTest.LocalStore.class,
        AgendaRepositoryTest.OfflineClient.class, AgendaRepositoryTest.PlanRenderer.class,
        AgendaRepositoryTest.ImagePublisher.class, AgendaRepositoryTest.InactiveScheduler.class})
public class AgendaRepositoryTest {
    private static final ZoneId PRAGUE = ZoneId.of("Europe/Prague");
    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private Context context;
    private PrivateStore store;
    private CalendarConfig config;
    private TimeZone originalZone;

    @Before public void setup() throws Exception {
        context = RuntimeEnvironment.getApplication();
        store = new PrivateStore(context);
        config = new CalendarConfig("https://example.test/calendar/", "synthetic", "password");
        originalZone = TimeZone.getDefault();
        OfflineClient.failure = new AgendaException(AgendaException.Reason.SIZE);
        OfflineClient.fetches = 0;
        PlanRenderer.plan = null;
        ImagePublisher.writes = 0;
        ImagePublisher.interactive = null;
    }

    @After public void cleanup() { TimeZone.setDefault(originalZone); }

    @Test public void replacedBoundaryWaitingForLockCannotDoWork() throws Exception { waitingBoundary(true); }
    @Test public void stoppedBoundaryWaitingForLockCannotDoWork() throws Exception { waitingBoundary(false); }

    @Test public void offlineRedrawReexpandsRawResourcesInTheNewZone() throws Exception {
        Instant fetched = Instant.ofEpochMilli(Instant.now().toEpochMilli());
        LocalDate eventDay = fetched.atZone(NEW_YORK).toLocalDate().plusDays(1);
        saveUnknownZoneEvent(fetched, eventDay);
        store.saveCalendar(config, new CalendarCache("tag", Map.of("/calendar/test.ics",
                new CalendarCache.Resource("1", "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:test\r\n"
                        + "DTSTART;TZID=Custom/Office:" + eventDay.format(DateTimeFormatter.BASIC_ISO_DATE) + "T090000\r\n"
                        + "SUMMARY:Appointment\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"))));
        TimeZone.setDefault(TimeZone.getTimeZone(NEW_YORK));

        assertFalse(new AgendaRepository(context).redraw());
        AgendaSnapshot refreshed = store.snapshot(config);
        assertEquals(NEW_YORK, refreshed.zone);
        assertEquals(fetched, refreshed.fetchedAt);
        assertEquals(eventDay.atTime(9, 0).atZone(NEW_YORK).toInstant(), refreshed.events.get(0).start.instant(NEW_YORK));
        assertEquals("09:00", PlanRenderer.plan.blocks.stream().filter(block -> block.text.equals("Appointment")).findFirst().orElseThrow().detail);
        assertEquals(0, OfflineClient.fetches);
        assertEquals(1, ImagePublisher.writes);
        assertEquals(Boolean.TRUE, ImagePublisher.interactive);
        assertFalse(context.getSharedPreferences("status", Context.MODE_PRIVATE).contains("last_success"));
    }

    @Test public void onlyTheOpenAppMayReplaceAMissingImage() throws Exception {
        saveUnknownZoneEvent(Instant.now(), LocalDate.now(PRAGUE).plusDays(1));
        TimeZone.setDefault(TimeZone.getTimeZone(PRAGUE));
        AgendaRepository repository = new AgendaRepository(context);
        assertFalse(repository.redraw(null, () -> false));
        assertEquals(Boolean.FALSE, ImagePublisher.interactive);
        assertFalse(repository.redraw());
        assertEquals(Boolean.TRUE, ImagePublisher.interactive);
    }

    @Test public void unchangedCalendarReusesOnlyTodaysExpansionOfTheSameResources() throws Exception {
        Instant now = Instant.ofEpochMilli(Instant.now().toEpochMilli());
        LocalDate tomorrow = now.atZone(PRAGUE).toLocalDate().plusDays(1);
        CalendarCache calendar = new CalendarCache("tag", Map.of("/calendar/raw.ics", new CalendarCache.Resource("1",
                "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:raw\r\nDTSTART;TZID=Europe/Prague:"
                        + tomorrow.format(DateTimeFormatter.BASIC_ISO_DATE) + "T090000\r\nSUMMARY:Raw\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n")));
        EventTime time = EventTime.at(tomorrow.atTime(10, 0).atZone(PRAGUE).toInstant());
        List<AgendaEvent> cached = List.of(new AgendaEvent("cached", "Cached", time, time));
        store.saveConfig(config);
        store.saveCalendar(config, calendar);
        TimeZone.setDefault(TimeZone.getTimeZone(PRAGUE));
        OfflineClient.failure = null;

        String source = AgendaRepository.source(context, calendar);
        store.saveSnapshot(config, new AgendaSnapshot(now, now.plusSeconds(86400 * 8), cached, 0, PRAGUE, source));
        assertFalse(new AgendaRepository(context).sync());
        assertTrue(shows("Cached"));
        assertFalse(shows("Raw"));
        assertEquals(now, store.snapshot(config).fetchedAt);
        assertEquals(Boolean.FALSE, ImagePublisher.interactive);
        assertTrue(context.getSharedPreferences("status", Context.MODE_PRIVATE).contains("last_success"));

        Instant yesterday = now.atZone(PRAGUE).minusDays(1).toInstant();
        for (AgendaSnapshot stale : List.of(new AgendaSnapshot(yesterday, now, cached, 0, PRAGUE, source),
                new AgendaSnapshot(now, now, cached, 0, NEW_YORK, source), new AgendaSnapshot(now, now, cached, 0, PRAGUE, "other/" + calendar.digest()),
                new AgendaSnapshot(now, now, cached, 0, PRAGUE))) {
            store.saveSnapshot(config, stale);
            assertFalse(new AgendaRepository(context).sync());
            assertTrue(shows("Raw"));
            assertFalse(shows("Cached"));
            assertEquals(source, store.snapshot(config).source);
        }
        assertEquals(5, OfflineClient.fetches);
    }

    @Test public void missingRawResourcesMarkTheTimeZoneChangeAndHideShiftedTimes() throws Exception {
        Instant fetched = Instant.now();
        saveUnknownZoneEvent(fetched, fetched.atZone(NEW_YORK).toLocalDate().plusDays(1));
        CalendarConfig other = new CalendarConfig(config.url, "other", "password");
        store.saveCalendar(other, new CalendarCache("different-account", Map.of()));
        TimeZone.setDefault(TimeZone.getTimeZone(NEW_YORK));

        assertFalse(new AgendaRepository(context).redraw());
        assertTrue(PlanRenderer.plan.blocks.stream().anyMatch(block -> block.text.equals("Změna časového pásma")));
        assertFalse(PlanRenderer.plan.blocks.stream().anyMatch(block -> block.text.equals("Appointment")));
        assertEquals(PRAGUE, store.snapshot(config).zone);
        assertEquals(0, OfflineClient.fetches);
        assertEquals(1, ImagePublisher.writes);
    }

    @Test public void interruptedAccountSwitchCannotPublishOldTitlesOnEitherRedrawPath() throws Exception {
        Instant fetched = Instant.now();
        saveUnknownZoneEvent(fetched, fetched.atZone(PRAGUE).toLocalDate().plusDays(1));
        TimeZone.setDefault(TimeZone.getTimeZone(PRAGUE));
        AgendaRepository repository = new AgendaRepository(context);
        for (CalendarConfig other : List.of(new CalendarConfig(config.url, "other", "password"),
                new CalendarConfig("https://example.test/other/", config.user, "password"))) {
            store.saveConfig(other);
            assertFalse(repository.redraw());
            assertFalse(repository.sync());
            assertEquals("SIZE", context.getSharedPreferences("status", Context.MODE_PRIVATE).getString("message", null));
        }
        assertEquals(2, OfflineClient.fetches);
        assertEquals(0, ImagePublisher.writes);
        assertNotNull(store.snapshot(config));
    }

    @Test public void sizeFailureKeepsThePreviouslySavedCalendarAndAgenda() throws Exception {
        Instant fetched = Instant.ofEpochMilli(Instant.now().toEpochMilli());
        saveUnknownZoneEvent(fetched, fetched.atZone(PRAGUE).toLocalDate().plusDays(1));
        CalendarCache previous = new CalendarCache("old", Map.of());
        store.saveCalendar(config, previous);
        TimeZone.setDefault(TimeZone.getTimeZone(PRAGUE));

        assertFalse(new AgendaRepository(context).sync());
        assertEquals("SIZE", context.getSharedPreferences("status", Context.MODE_PRIVATE).getString("message", null));
        assertEquals(previous, store.calendar(config));
        assertEquals(fetched, store.snapshot(config).fetchedAt);
        assertTrue(PlanRenderer.plan.blocks.stream().anyMatch(block -> block.text.equals("Appointment")));
    }

    private static boolean shows(String title) {
        return PlanRenderer.plan.blocks.stream().anyMatch(block -> block.text.equals(title));
    }

    private void saveUnknownZoneEvent(Instant fetched, LocalDate day) throws Exception {
        EventTime time = EventTime.at(day.atTime(9, 0).atZone(PRAGUE).toInstant());
        store.saveConfig(config);
        store.saveSnapshot(config, new AgendaSnapshot(fetched, fetched.plusSeconds(86400 * 8),
                List.of(new AgendaEvent("test", "Appointment", time, time)), 0, PRAGUE));
    }

    private void waitingBoundary(boolean replace) throws Exception {
        context.getSharedPreferences("schedule", Context.MODE_PRIVATE).edit().putString("boundary_id", "first").commit();
        context.getSharedPreferences("status", Context.MODE_PRIVATE).edit().putString("message", "sentinel").commit();
        AgendaRepository repository = new AgendaRepository(context);
        Field lockField = AgendaRepository.class.getDeclaredField("LOCK");
        lockField.setAccessible(true);
        Object lock = lockField.get(null);
        AtomicBoolean stopped = new AtomicBoolean();
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch ready = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            ready.countDown();
            try { assertFalse(repository.redraw("first", stopped::get)); }
            catch (Throwable e) { error.set(e); }
        });
        synchronized (lock) {
            worker.start();
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            if (replace) context.getSharedPreferences("schedule", Context.MODE_PRIVATE).edit().putString("boundary_id", "replacement").commit();
            else stopped.set(true);
        }
        worker.join(5000);
        assertFalse(worker.isAlive());
        if (error.get() != null) throw new AssertionError(error.get());
        assertEquals("sentinel", context.getSharedPreferences("status", Context.MODE_PRIVATE).getString("message", null));
        assertTrue(Scheduler.currentBoundary(context, replace ? "replacement" : "first"));
        assertFalse(context.getSharedPreferences("output", Context.MODE_PRIVATE).contains("uri"));
        assertEquals(0, ImagePublisher.writes);
    }

    @Implements(value = PrivateStore.class, isInAndroidSdk = false)
    public static class LocalStore {
        @Implementation protected SecretKey key() { return new SecretKeySpec(new byte[32], "AES"); }
    }

    @Implements(value = CalDavClient.class, isInAndroidSdk = false)
    public static class OfflineClient {
        static AgendaException failure;
        static int fetches;
        @Implementation protected CalendarCache fetch(CalendarConfig config, CalendarCache previous) throws AgendaException {
            fetches++;
            if (failure != null) throw failure;
            return previous;
        }
    }

    @Implements(value = AgendaRenderer.class, isInAndroidSdk = false)
    public static class PlanRenderer {
        static AgendaPlan plan;
        @Implementation protected byte[] render(AgendaSnapshot snapshot, Instant now, ZoneId zone) {
            plan = AgendaPlan.create(snapshot, now, zone, (text, style) -> 44);
            return new byte[]{1};
        }
    }

    @Implements(value = MediaImage.class, isInAndroidSdk = false)
    public static class ImagePublisher {
        static int writes;
        static Boolean interactive;
        @Implementation protected boolean publish(byte[] png, boolean interactive) {
            writes++;
            ImagePublisher.interactive = interactive;
            return true;
        }
    }

    @Implements(value = Scheduler.class, isInAndroidSdk = false)
    public static class InactiveScheduler {
        @Implementation protected static void ensure(Context context) {}
        @Implementation protected static void boundary(Context context, AgendaSnapshot snapshot, Instant now, ZoneId zone,
                                                       boolean fromBoundary) {}
    }
}
