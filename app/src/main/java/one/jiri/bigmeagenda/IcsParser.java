package one.jiri.bigmeagenda;

import biweekly.ICalendar;
import biweekly.component.VEvent;
import biweekly.io.TimezoneAssignment;
import biweekly.io.scribe.component.RawComponentScribe;
import biweekly.io.scribe.property.RawPropertyScribe;
import biweekly.io.text.ICalReader;
import biweekly.property.DateOrDateTimeProperty;
import biweekly.property.ExceptionDates;
import biweekly.property.ICalProperty;
import biweekly.property.RawProperty;
import biweekly.property.RecurrenceDates;
import biweekly.util.DateTimeComponents;
import biweekly.util.Duration;
import biweekly.util.ICalDate;
import biweekly.util.Period;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.dmfs.rfc5545.recur.InvalidRecurrenceRuleException;
import org.dmfs.rfc5545.recur.RecurrenceRule;

public final class IcsParser {
    public static final int MAX_EVENTS = 4000;

    public List<AgendaEvent> parse(List<String> calendars, ZoneId zone, Instant from, Instant until)
            throws AgendaException {
        if (!until.isAfter(from)) throw new IllegalArgumentException("range");
        try {
            Map<String, Series> series = new LinkedHashMap<>();
            int count = 0;
            for (String source : calendars) {
                String trimmed = source.trim();
                if (!trimmed.startsWith("BEGIN:VCALENDAR") || !trimmed.endsWith("END:VCALENDAR")) throw invalid();
                try (ICalReader reader = new ICalReader(source)) {
                    // The device TZDB avoids eagerly expanding untrusted VTIMEZONE rules.
                    reader.registerScribe(new RawComponentScribe("VTIMEZONE"));
                    reader.registerScribe(new RawPropertyScribe("RRULE"));
                    ICalendar calendar = reader.readNext();
                    if (calendar == null || hasErrors(reader) || calendar.getEvents().isEmpty()) throw invalid();
                    for (VEvent event : calendar.getEvents()) {
                        if (++count > MAX_EVENTS) throw new AgendaException(AgendaException.Reason.SIZE);
                        collect(series, event, calendar, zone);
                    }
                    if (reader.readNext() != null || hasErrors(reader)) throw invalid();
                }
            }

            RecurrenceExpansion expansion = new RecurrenceExpansion(zone, from, until);
            for (Series entry : series.values()) expansion.add(entry);
            return expansion.sortedEvents();
        } catch (AgendaException e) {
            throw e;
        } catch (IOException | RuntimeException | InvalidRecurrenceRuleException e) {
            throw invalid();
        }
    }

    private static boolean hasErrors(ICalReader reader) {
        // Warning 37 indicates the device recognized a TZID without using an embedded definition.
        return reader.getWarnings().stream().anyMatch(w -> !Integer.valueOf(37).equals(w.getCode()));
    }

    private static void collect(Map<String, Series> all, VEvent event, ICalendar calendar, ZoneId zone)
            throws AgendaException, InvalidRecurrenceRuleException {
        String uid = event.getUid() == null ? null : event.getUid().getValue();
        if (uid == null || uid.isEmpty() || uid.length() > 1024) throw invalid();
        Series series = all.computeIfAbsent(uid, Series::new);
        boolean cancelled = event.getStatus() != null && event.getStatus().isCancelled();
        Time start = time(event.getDateStart(), calendar);
        Time recurrenceId = time(event.getRecurrenceId(), calendar);
        if (start == null && (!cancelled || recurrenceId == null)) throw invalid();
        List<RawProperty> rules = event.getExperimentalProperties("RRULE");
        if (rules.size() > 1) throw invalid();
        if (!event.getExceptionRules().isEmpty() || (recurrenceId != null
                && (!event.getRecurrenceId().getParameters().get("RANGE").isEmpty() || !rules.isEmpty()
                || !event.getExceptionDates().isEmpty() || !event.getRecurrenceDates().isEmpty()))) {
            throw new AgendaException(AgendaException.Reason.EXPANSION);
        }

        String title = cleanTitle(event.getSummary() == null ? null : event.getSummary().getValue());
        int sequence = event.getSequence() == null ? 0 : event.getSequence().getValue();
        long stamp = event.getDateTimeStamp() == null ? 0 : event.getDateTimeStamp().getValue().getTime();
        EventTime end = null;
        Length length = null;
        if (start != null) {
            Time explicitEnd = time(event.getDateEnd(), calendar);
            if (explicitEnd != null && event.getDuration() != null) throw invalid();
            if (explicitEnd != null) {
                requireKind(start, explicitEnd);
                end = explicitEnd.value;
                length = start.value.kind == EventTime.Kind.DATE
                        ? new Length(ChronoUnit.DAYS.between(start.local, explicitEnd.local), 0)
                        : new Length(0, ChronoUnit.SECONDS.between(start.value.instant(zone), end.instant(zone)));
            } else {
                length = event.getDuration() == null
                        ? new Length(start.value.kind == EventTime.Kind.DATE ? 1 : 0, 0)
                        : length(event.getDuration().getValue(), start);
                end = length.end(start, start.zone, zone);
            }
            validateEnd(start.value, end, zone);
        }

        if (recurrenceId != null) {
            Override candidate = new Override(recurrenceId, cancelled ? null : new AgendaEvent(uid, title, start.value, end),
                    sequence, stamp);
            series.overrides.merge(recurrenceId.value.identity(zone), candidate,
                    (a, b) -> newer(a.sequence, a.stamp, a.event == null, b.sequence, b.stamp, b.event == null) ? a : b);
            return;
        }

        RecurrenceRule rule = rules.isEmpty() ? null
                : new RecurrenceRule(rules.get(0).getValue(), RecurrenceRule.RfcMode.RFC5545_STRICT);
        if (rule != null) RecurrenceExpansion.validate(rule, start);
        List<Time> excluded = new ArrayList<>();
        for (ExceptionDates property : event.getExceptionDates()) {
            for (ICalDate date : property.getValues()) {
                Time exception = time(date, property, calendar);
                requireKind(start, exception);
                excluded.add(exception);
            }
        }
        List<AdditionalDate> added = new ArrayList<>();
        for (RecurrenceDates property : event.getRecurrenceDates()) {
            for (ICalDate date : property.getDates()) {
                Time additional = time(date, property, calendar);
                requireKind(start, additional);
                added.add(new AdditionalDate(additional, null));
            }
            for (Period period : property.getPeriods()) {
                Time additional = time(period.getStartDate(), property, calendar);
                requireKind(start, additional);
                if (start.value.kind == EventTime.Kind.DATE) throw invalid();
                EventTime periodEnd;
                if (period.getEndDate() != null) {
                    Time explicit = time(period.getEndDate(), property, calendar);
                    requireKind(additional, explicit);
                    periodEnd = explicit.value;
                } else {
                    periodEnd = length(period.getDuration(), additional).end(additional, additional.zone, zone);
                }
                if (!periodEnd.instant(zone).isAfter(additional.value.instant(zone))) throw invalid();
                added.add(new AdditionalDate(additional, periodEnd));
            }
        }

        Master old = series.master;
        if (old == null || !newer(old.sequence, old.stamp, old.cancelled, sequence, stamp, cancelled)) {
            series.master = new Master(start, end, length, title, cancelled, sequence, stamp, rule, excluded, added);
        }
    }

    private static boolean newer(int aSequence, long aStamp, boolean aCancelled,
                                 int bSequence, long bStamp, boolean bCancelled) {
        if (aSequence != bSequence) return aSequence > bSequence;
        if (aStamp != bStamp) return aStamp > bStamp;
        return aCancelled || !bCancelled;
    }

    private static Time time(DateOrDateTimeProperty property, ICalendar calendar) throws AgendaException {
        return property == null ? null : time(property.getValue(), property, calendar);
    }

    private static Time time(ICalDate date, ICalProperty property, ICalendar calendar) throws AgendaException {
        if (date == null || date.getRawComponents() == null) throw invalid();
        DateTimeComponents raw = date.getRawComponents();
        LocalDate day = LocalDate.of(raw.getYear(), raw.getMonth(), raw.getDate());
        TimezoneAssignment assigned = calendar.getTimezoneInfo().getTimezone(property);
        String tzid = property.getParameters().getTimezoneId();
        if (!date.hasTime()) {
            if (assigned != null || tzid != null) throw invalid();
            return new Time(EventTime.date(day), day.atStartOfDay(), null);
        }
        LocalDateTime local = day.atTime(raw.getHour(), raw.getMinute(), raw.getSecond());
        if (raw.isUtc()) return new Time(EventTime.at(local.toInstant(ZoneOffset.UTC)), local, ZoneOffset.UTC);
        if (assigned != null) {
            ZoneId zone = assigned.getTimeZone().toZoneId();
            return new Time(EventTime.at(local.atZone(zone).toInstant()), local, zone);
        }
        if (tzid != null) throw invalid();
        return new Time(EventTime.floating(local), local, null);
    }

    static void requireKind(Time start, Time other) throws AgendaException {
        if (start.value.kind != other.value.kind) throw invalid();
    }

    private static void validateEnd(EventTime start, EventTime end, ZoneId zone) throws AgendaException {
        if (end.instant(zone).isBefore(start.instant(zone))
                || (start.kind == EventTime.Kind.DATE && end.value.equals(start.value))) throw invalid();
    }

    private static Length length(Duration duration, Time start) throws AgendaException {
        if (duration == null || duration.isPrior()) throw invalid();
        long days = n(duration.getWeeks()) * 7 + n(duration.getDays());
        long seconds = n(duration.getHours()) * 3600 + n(duration.getMinutes()) * 60 + n(duration.getSeconds());
        if (start.value.kind == EventTime.Kind.DATE && (duration.hasTime() || days == 0)) throw invalid();
        return new Length(days, seconds);
    }

    private static long n(Integer value) { return value == null ? 0 : value; }

    static String cleanTitle(String title) {
        if (title == null || title.trim().isEmpty()) return "Bez názvu";
        String clean = title.replaceAll("[\\p{Cc}\\p{Cf}\\s]+", " ").trim();
        if (clean.isEmpty()) return "Bez názvu";
        int end = clean.offsetByCodePoints(0, Math.min(300, clean.codePointCount(0, clean.length())));
        return clean.substring(0, end);
    }

    static AgendaException invalid() { return new AgendaException(AgendaException.Reason.ICS); }

    static final class Series {
        final String uid;
        Master master;
        final Map<String, Override> overrides = new LinkedHashMap<>();

        Series(String uid) {
            this.uid = uid;
        }
    }

    record Time(EventTime value, LocalDateTime local, ZoneId zone) {}

    record Length(long days, long seconds) {
        EventTime end(Time start, ZoneId recurrenceZone, ZoneId deviceZone) {
            return switch (start.value.kind) {
                case DATE -> EventTime.date(start.local.toLocalDate().plusDays(days));
                case FLOATING -> floatingEnd(start.local.plusDays(days), deviceZone);
                case INSTANT -> EventTime.at(start.value.instant(deviceZone).atZone(recurrenceZone)
                        .plusDays(days).plusSeconds(seconds).toInstant());
            };
        }

        private EventTime floatingEnd(LocalDateTime wall, ZoneId deviceZone) {
            if (seconds == 0) return EventTime.floating(wall);
            Instant end = wall.atZone(deviceZone).toInstant().plusSeconds(seconds);
            LocalDateTime localEnd = end.atZone(deviceZone).toLocalDateTime();
            return localEnd.atZone(deviceZone).toInstant().equals(end) ? EventTime.floating(localEnd) : EventTime.at(end);
        }
    }

    record Master(Time start, EventTime end, Length length, String title, boolean cancelled,
                  int sequence, long stamp, RecurrenceRule rule, List<Time> excluded, List<AdditionalDate> added) {}
    record Override(Time identity, AgendaEvent event, int sequence, long stamp) {}
    record AdditionalDate(Time start, EventTime end) {}
}
