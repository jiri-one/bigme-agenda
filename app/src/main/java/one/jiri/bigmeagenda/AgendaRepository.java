package one.jiri.bigmeagenda;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.function.BooleanSupplier;

public final class AgendaRepository {
    private static final Object LOCK = new Object();
    private final Context context;
    private final PrivateStore store;
    private final SharedPreferences state;
    public AgendaRepository(Context context) {
        this.context = context.getApplicationContext();
        store = new PrivateStore(this.context);
        state = this.context.getSharedPreferences("status", Context.MODE_PRIVATE);
    }
    public CalendarConfig config() throws IOException, GeneralSecurityException { synchronized (LOCK) { return store.config(); } }
    public void save(CalendarConfig config) throws IOException, GeneralSecurityException {
        synchronized (LOCK) {
            CalendarConfig old;
            try { old = store.config(); } catch (IOException | GeneralSecurityException e) { old = null; }
            store.saveConfig(config);
            if (old == null || !old.url.equals(config.url) || !old.user.equals(config.user)) store.clearCalendar();
            Scheduler.ensure(context);
            status("waiting");
            Scheduler.refreshAfterSave(context);
        }
    }
    public void requestRefresh() { status("waiting"); Scheduler.refresh(context); }
    public boolean sync() {
        synchronized (LOCK) {
            try {
                CalendarConfig config;
                try { config = store.config(); }
                catch (IOException e) { throw new AgendaException(AgendaException.Reason.STORAGE); }
                if (config == null) { status("unconfigured"); return false; }
                status("fetching");
                CalendarCache previous = store.calendar(config);
                CalendarCache calendar = new CalDavClient().fetch(config, previous);
                ZoneId zone = ZoneId.systemDefault();
                Instant now = Instant.now();
                AgendaSnapshot stored = todaysExpansion(config, calendar, now, zone);
                AgendaSnapshot snapshot = stored != null ? stored : expand(calendar, now, zone);
                try {
                    if (calendar != previous) store.saveCalendar(config, calendar);
                    if (snapshot != stored) store.saveSnapshot(config, snapshot);
                } catch (AgendaException e) {
                    throw e;
                } catch (IOException e) { throw new AgendaException(AgendaException.Reason.STORAGE, true); }
                boolean changed = render(snapshot, Instant.now(), zone, null, () -> false, false);
                state.edit().putLong("last_success", now.toEpochMilli()).apply();
                status(changed ? "updated" : "unchanged");
                return false;
            } catch (AgendaException e) {
                redrawAfterFailure();
                status(e.reason.name());
                return e.retryable;
            } catch (IOException e) {
                redrawAfterFailure();
                status("NETWORK");
                return true;
            } catch (GeneralSecurityException | RuntimeException e) {
                status("STORAGE");
                return false;
            }
        }
    }
    public boolean redraw() { return redraw(null, () -> false, true); }
    boolean redraw(String boundaryId, BooleanSupplier stopped) { return redraw(boundaryId, stopped, false); }
    private boolean redraw(String boundaryId, BooleanSupplier stopped, boolean interactive) {
        synchronized (LOCK) {
            if (!active(boundaryId, stopped)) return false;
            try {
                CalendarConfig config = store.config();
                Instant now = Instant.now();
                ZoneId zone = ZoneId.systemDefault();
                AgendaSnapshot snapshot = cachedSnapshot(config, zone);
                if (snapshot == null && config != null) return false;
                render(snapshot, now, zone, boundaryId, stopped, interactive);
                if (config != null) Scheduler.ensure(context);
                return false;
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
                status("STORAGE");
                return true;
            }
        }
    }
    private void redrawAfterFailure() {
        try {
            ZoneId zone = ZoneId.systemDefault();
            AgendaSnapshot snapshot = cachedSnapshot(store.config(), zone);
            if (snapshot != null) render(snapshot, Instant.now(), zone, null, () -> false, false);
        } catch (IOException | GeneralSecurityException | RuntimeException ignored) {}
    }
    private AgendaSnapshot cachedSnapshot(CalendarConfig config, ZoneId zone) throws IOException, GeneralSecurityException {
        AgendaSnapshot snapshot = store.snapshot(config);
        if (snapshot == null || snapshot.matchesZone(zone)) return snapshot;
        CalendarCache calendar = store.calendar(config);
        if (calendar == null) return snapshot;
        AgendaSnapshot expanded = expand(calendar, snapshot.fetchedAt, zone);
        store.saveSnapshot(config, expanded);
        return expanded;
    }
    // Expansion dominates a refresh's CPU time, and the same resources give the same agenda for the whole day.
    private AgendaSnapshot todaysExpansion(CalendarConfig config, CalendarCache calendar, Instant now, ZoneId zone) {
        AgendaSnapshot stored;
        try { stored = store.snapshot(config); }
        catch (IOException | GeneralSecurityException e) { return null; }
        boolean current = stored != null && stored.source != null && zone.equals(stored.zone)
                && stored.fetchedAt.atZone(zone).toLocalDate().equals(now.atZone(zone).toLocalDate())
                && stored.source.equals(source(context, calendar));
        return current ? stored : null;
    }
    // An app update can expand the same resources differently.
    static String source(Context context, CalendarCache calendar) {
        long installed;
        try { installed = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).lastUpdateTime; }
        catch (PackageManager.NameNotFoundException e) { installed = 0; }
        return installed + "/" + calendar.digest();
    }
    private AgendaSnapshot expand(CalendarCache calendar, Instant fetchedAt, ZoneId zone) {
        LocalDate day = fetchedAt.atZone(zone).toLocalDate();
        Instant from = day.minusDays(2).atStartOfDay(zone).toInstant();
        Instant until = day.plusDays(9).atStartOfDay(zone).toInstant();
        Iterable<String> sources = () -> calendar.resources().values().stream().map(CalendarCache.Resource::data).iterator();
        IcsParser.Result result = new IcsParser().parse(sources, zone, from, until);
        return new AgendaSnapshot(fetchedAt, day.plusDays(8).atStartOfDay(zone).toInstant(),
                result.events(), result.skipped(), zone, source(context, calendar));
    }
    private boolean active(String boundaryId, BooleanSupplier stopped) {
        return !stopped.getAsBoolean() && (boundaryId == null || Scheduler.currentBoundary(context, boundaryId));
    }
    private boolean render(AgendaSnapshot snapshot, Instant now, ZoneId zone, String boundaryId, BooleanSupplier stopped,
                           boolean interactive) throws AgendaException {
        try {
            boolean changed = new MediaImage(context).publish(new AgendaRenderer().render(snapshot, now, zone), interactive);
            if (snapshot != null && active(boundaryId, stopped)) Scheduler.boundary(context, snapshot, now, zone, boundaryId != null);
            return changed;
        } catch (IOException | RuntimeException e) { throw new AgendaException(AgendaException.Reason.STORAGE, true); }
    }
    private void status(String value) { state.edit().putString("message", value).apply(); }
}
