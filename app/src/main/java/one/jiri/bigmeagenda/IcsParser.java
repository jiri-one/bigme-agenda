package one.jiri.bigmeagenda;

import biweekly.ICalendar;
import biweekly.component.VEvent;
import biweekly.io.ParseWarning;
import biweekly.io.TimezoneAssignment;
import biweekly.io.scribe.ScribeIndex;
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
import com.github.mangstadt.vinnie.VObjectProperty;
import com.github.mangstadt.vinnie.io.Context;
import com.github.mangstadt.vinnie.io.SyntaxRules;
import com.github.mangstadt.vinnie.io.VObjectDataAdapter;
import com.github.mangstadt.vinnie.io.VObjectReader;
import com.github.mangstadt.vinnie.io.Warning;
import java.io.IOException;
import java.io.StringReader;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.dmfs.rfc5545.recur.InvalidRecurrenceRuleException;
import org.dmfs.rfc5545.recur.RecurrenceRule;

public final class IcsParser {
    public static final int MAX_EVENTS = 4000;
    private static final Set<String> AGENDA_PROPERTIES = Set.of(
            "DTSTART", "DTEND", "DURATION", "RRULE", "RDATE", "EXDATE", "RECURRENCE-ID", "STATUS", "SUMMARY");
    private static final Pattern TITLE_SPACE = Pattern.compile("[\\p{Cc}\\p{Cf}\\s]+");
    private static final List<String> EVENT_COMPONENT = List.of("VCALENDAR", "VEVENT");
    private static final Pattern PROPERTY_NAME = Pattern.compile("^([a-zA-Z0-9-]+)(?:[;:\\s]|$)");
    private static final ScribeIndex SCRIBES = new ScribeIndex();

    static {
        // The device TZDB avoids eagerly expanding untrusted VTIMEZONE rules.
        SCRIBES.register(new RawComponentScribe("VTIMEZONE"));
        SCRIBES.register(new RawPropertyScribe("RRULE"));
        SCRIBES.register(new RawPropertyScribe("EXRULE"));
    }

    record Result(List<AgendaEvent> events, int skipped) {}

    Result parse(Iterable<String> calendars, ZoneId zone, Instant from, Instant until) {
        if (!until.isAfter(from)) throw new IllegalArgumentException("range");
        Map<String, Series> series = new LinkedHashMap<>();
        int skipped = 0;
        for (String source : calendars) {
            try {
                readResource(source, zone).forEach((uid, entry) -> series.merge(uid, entry, IcsParser::merge));
            } catch (IOException | RuntimeException | InvalidRecurrenceRuleException e) {
                skipped++;
            }
        }

        RecurrenceExpansion expansion = new RecurrenceExpansion(zone, from, until);
        for (Series entry : series.values()) {
            try {
                expansion.add(entry);
            } catch (AgendaException | RuntimeException e) {
                skipped++;
            }
        }
        return new Result(expansion.sortedEvents(), skipped);
    }

    private static Map<String, Series> readResource(String source, ZoneId zone)
            throws IOException, InvalidRecurrenceRuleException {
        String trimmed = source.trim();
        String begin = "BEGIN:VCALENDAR", end = "END:VCALENDAR";
        if (!trimmed.regionMatches(true, 0, begin, 0, begin.length())
                || !trimmed.regionMatches(true, trimmed.length() - end.length(), end, 0, end.length())) throw invalid();
        Map<String, Series> parsed = new LinkedHashMap<>();
        try (ICalReader reader = new ICalReader(source)) {
            reader.setScribeIndex(SCRIBES);
            ICalendar calendar = reader.readNext();
            if (calendar == null) throw invalid();
            if (calendar.getEvents().isEmpty()) {
                if (calendar.getTodos().isEmpty() && calendar.getJournals().isEmpty() && calendar.getFreeBusies().isEmpty()) {
                    throw invalid();
                }
            } else {
                checkWarnings(source, reader.getWarnings());
                for (VEvent event : calendar.getEvents()) collect(parsed, event, calendar, zone);
            }
            if (reader.readNext() != null) throw invalid();
        }
        return parsed;
    }

    private static void checkWarnings(String source, List<ParseWarning> warnings) throws IOException {
        Set<Integer> lines = new HashSet<>();
        for (ParseWarning warning : warnings) {
            Integer line = warning.getLineNumber();
            String property = warning.getPropertyName();
            if (line != null && (property == null || agendaProperty(property))) lines.add(line);
        }
        if (lines.isEmpty()) return;

        // Biweekly warnings carry line numbers but omit the containing component.
        try (VObjectReader reader = new VObjectReader(new StringReader(source), SyntaxRules.iCalendar())) {
            class EventWarnings extends VObjectDataAdapter {
                boolean failed;

                @java.lang.Override public void onProperty(VObjectProperty property, Context context) {
                    check(property.getName(), context);
                }

                @java.lang.Override public void onWarning(Warning warning, VObjectProperty property, Exception cause, Context context) {
                    if (property != null) {
                        check(property.getName(), context);
                    } else if (warning == Warning.MALFORMED_LINE && lines.contains(context.getLineNumber())) {
                        Matcher name = PROPERTY_NAME.matcher(context.getUnfoldedLine());
                        if (name.find()) check(name.group(1), context);
                    }
                }

                private void check(String property, Context context) {
                    List<String> parents = context.getParentComponents();
                    if (lines.contains(context.getLineNumber()) && parents.equals(EVENT_COMPONENT)
                            && agendaProperty(property)) {
                        failed = true;
                        context.stop();
                    }
                }
            }
            EventWarnings eventWarnings = new EventWarnings();
            reader.parse(eventWarnings);
            if (eventWarnings.failed) throw invalid();
        }
    }

    private static boolean agendaProperty(String property) {
        return AGENDA_PROPERTIES.contains(property.toUpperCase(Locale.ROOT));
    }

    private static Series merge(Series original, Series incoming) {
        Master old = original.master;
        Master candidate = incoming.master;
        if (candidate != null && (old == null
                || !newer(old.sequence, old.stamp, old.cancelled, candidate.sequence, candidate.stamp, candidate.cancelled))) {
            original.master = candidate;
        }
        incoming.overrides.forEach((id, override) -> original.overrides.merge(id, override, IcsParser::newerOverride));
        return original;
    }

    private static Override newerOverride(Override a, Override b) {
        return newer(a.sequence, a.stamp, a.event == null, b.sequence, b.stamp, b.event == null) ? a : b;
    }

    private static void collect(Map<String, Series> all, VEvent event, ICalendar calendar, ZoneId zone)
            throws AgendaException, InvalidRecurrenceRuleException {
        String uid = event.getUid() == null ? null : event.getUid().getValue();
        if (uid == null || uid.isEmpty() || uid.length() > 1024) throw invalid();
        Series series = all.computeIfAbsent(uid, Series::new);
        boolean cancelled = event.getStatus() != null && event.getStatus().isCancelled();
        Time start = time(event.getDateStart(), calendar, zone);
        Time recurrenceId = time(event.getRecurrenceId(), calendar, zone);
        if (start == null && (!cancelled || recurrenceId == null)) throw invalid();
        if (event.getDateEnd() != null && event.getDuration() != null) throw invalid();
        List<RawProperty> rules = event.getExperimentalProperties("RRULE");
        if (rules.size() > 1) throw invalid();
        if (!event.getExperimentalProperties("EXRULE").isEmpty() || (recurrenceId != null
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
            Time explicitEnd = time(event.getDateEnd(), calendar, zone);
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
            series.overrides.merge(recurrenceId.value.identity(zone), candidate, IcsParser::newerOverride);
            return;
        }

        RecurrenceRule rule = rules.isEmpty() ? null
                : new RecurrenceRule(rules.get(0).getValue(), RecurrenceRule.RfcMode.RFC5545_STRICT);
        if (rule != null) RecurrenceExpansion.validate(rule, start);
        List<Time> excluded = new ArrayList<>();
        for (ExceptionDates property : event.getExceptionDates()) {
            for (ICalDate date : property.getValues()) {
                Time exception = time(date, property, calendar, zone);
                requireKind(start, exception);
                excluded.add(exception);
            }
        }
        List<AdditionalDate> added = new ArrayList<>();
        for (RecurrenceDates property : event.getRecurrenceDates()) {
            for (ICalDate date : property.getDates()) {
                Time additional = time(date, property, calendar, zone);
                requireKind(start, additional);
                added.add(new AdditionalDate(additional, null));
            }
            for (Period period : property.getPeriods()) {
                Time additional = time(period.getStartDate(), property, calendar, zone);
                requireKind(start, additional);
                if (start.value.kind == EventTime.Kind.DATE) throw invalid();
                EventTime periodEnd;
                if (period.getEndDate() != null) {
                    Time explicit = time(period.getEndDate(), property, calendar, zone);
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

    private static Time time(DateOrDateTimeProperty property, ICalendar calendar, ZoneId deviceZone) throws AgendaException {
        return property == null ? null : time(property.getValue(), property, calendar, deviceZone);
    }

    private static Time time(ICalDate date, ICalProperty property, ICalendar calendar, ZoneId deviceZone) throws AgendaException {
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
        if (assigned != null || tzid != null) {
            ZoneId zone = assigned == null ? deviceZone : assigned.getTimeZone().toZoneId();
            return new Time(EventTime.at(local.atZone(zone).toInstant()), local, zone);
        }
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
        String clean = TITLE_SPACE.matcher(title).replaceAll(" ").trim();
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
