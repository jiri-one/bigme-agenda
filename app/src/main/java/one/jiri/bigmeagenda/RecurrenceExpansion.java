package one.jiri.bigmeagenda;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import one.jiri.bigmeagenda.IcsParser.AdditionalDate;
import one.jiri.bigmeagenda.IcsParser.Master;
import one.jiri.bigmeagenda.IcsParser.Series;
import one.jiri.bigmeagenda.IcsParser.Time;
import org.dmfs.rfc5545.DateTime;
import org.dmfs.rfc5545.recur.Freq;
import org.dmfs.rfc5545.recur.RecurrenceRule;
import org.dmfs.rfc5545.recur.RecurrenceRule.Part;
import org.dmfs.rfc5545.recur.RecurrenceRuleIterator;

final class RecurrenceExpansion {
    private static final int MAX_RULE_STEPS = 100_000;

    private final ZoneId zone;
    private final Instant from;
    private final Instant until;
    private final List<AgendaEvent> events = new ArrayList<>();

    RecurrenceExpansion(ZoneId zone, Instant from, Instant until) {
        this.zone = zone;
        this.from = from;
        this.until = until;
    }

    List<AgendaEvent> sortedEvents() {
        events.sort(Comparator.comparing((AgendaEvent event) -> event.start.instant(zone)).thenComparing(event -> event.uid));
        return events;
    }

    void add(Series series) throws AgendaException {
        Master master = series.master;
        if (master != null && master.cancelled()) return;
        Map<String, AgendaEvent> visible = new LinkedHashMap<>();
        Set<String> excluded = new HashSet<>(series.overrides.keySet());
        if (master != null) {
            for (Time exception : master.excluded()) excluded.add(exception.value().identity(zone));
            // An RDATE period supplies the duration when it shares a start with the rule.
            Map<String, AdditionalDate> additionalDates = new LinkedHashMap<>();
            for (AdditionalDate date : master.added()) {
                additionalDates.merge(date.start().value().identity(zone), date, (a, b) -> a.end() != null ? a : b);
            }
            for (AdditionalDate date : additionalDates.values()) {
                Time start = date.start();
                EventTime end = date.end() == null ? master.length().end(start, master.start().zone(), zone) : date.end();
                addBase(series, visible, excluded, start, end);
            }
            excluded.addAll(additionalDates.keySet());
            addBase(series, visible, excluded, master.start(), master.end());
            expandRule(series, visible, excluded);
        }
        for (IcsParser.Override override : series.overrides.values()) {
            if (master != null) IcsParser.requireKind(master.start(), override.identity());
            AgendaEvent event = override.event();
            if (event != null) addVisible(visible, override.identity().value().identity(zone), event);
        }
        events.addAll(visible.values());
    }

    private void addBase(Series series, Map<String, AgendaEvent> visible, Set<String> excluded, Time start,
                         EventTime end) throws AgendaException {
        String identity = start.value().identity(zone);
        if (!excluded.contains(identity)) {
            addVisible(visible, identity, new AgendaEvent(series.uid, series.master.title(), start.value(), end));
        }
    }

    private void addVisible(Map<String, AgendaEvent> visible, String identity, AgendaEvent event) throws AgendaException {
        Instant start = event.start.instant(zone);
        Instant end = event.end.instant(zone);
        if (start.isBefore(until) && (start.equals(end) ? !start.isBefore(from) : end.isAfter(from))) {
            visible.put(identity, event);
            if (events.size() + visible.size() > IcsParser.MAX_EVENTS) throw new AgendaException(AgendaException.Reason.SIZE);
        }
    }

    static void validate(RecurrenceRule rule, Time start) throws AgendaException {
        DateTime ruleEnd = rule.getUntil();
        EventTime.Kind kind = start.value().kind;
        Freq frequency = rule.getFreq();
        int hours = parts(rule, Part.BYHOUR), minutes = parts(rule, Part.BYMINUTE), seconds = parts(rule, Part.BYSECOND);
        if (ruleEnd != null) {
            if (ruleEnd.isAllDay() != (kind == EventTime.Kind.DATE)
                    || ruleEnd.isFloating() != (kind != EventTime.Kind.INSTANT)) throw IcsParser.invalid();
            local(ruleEnd);
        }
        if (kind == EventTime.Kind.DATE && (frequency.compareTo(Freq.DAILY) > 0
                || rule.hasPart(Part.BYHOUR) || rule.hasPart(Part.BYMINUTE) || rule.hasPart(Part.BYSECOND))) {
            throw IcsParser.invalid();
        }
        int dates = switch (frequency) {
            case YEARLY -> 366;
            case MONTHLY -> 31;
            case WEEKLY -> 7;
            default -> 1;
        };
        if ((long) dates * hours * minutes * seconds > IcsParser.MAX_EVENTS) {
            throw new AgendaException(AgendaException.Reason.SIZE);
        }
    }

    private static int parts(RecurrenceRule rule, Part part) {
        List<Integer> parts = rule.getByPart(part);
        return parts == null ? 1 : Math.max(1, parts.size());
    }

    private void expandRule(Series series, Map<String, AgendaEvent> visible, Set<String> excluded) throws AgendaException {
        Master master = series.master;
        RecurrenceRule rule = master.rule();
        Time first = master.start();
        ZoneId effectiveZone = first.zone() == null ? zone : first.zone();
        if (rule == null || !first.value().instant(zone).isBefore(until)) return;

        DateTime ruleEnd = rule.getUntil();
        Integer count = rule.getCount();
        if (count != null && count == 1) return;
        // Leave room for offset changes when subtracting a nominal duration.
        LocalDateTime earliest = from.minusSeconds(master.length().seconds()).atZone(effectiveZone).toLocalDateTime()
                .minusDays(master.length().days() + 2);
        if (count == null && ruleEnd != null) {
            LocalDateTime last = ruleEnd.isFloating() ? local(ruleEnd)
                    : Instant.ofEpochMilli(ruleEnd.getTimestamp()).atZone(effectiveZone).toLocalDateTime();
            if (last.isBefore(earliest)) return;
        }

        int remainingSteps = MAX_RULE_STEPS;
        boolean seek = count == null && earliest.isAfter(first.local());
        if (seek) {
            long steps = seekSteps(rule, first.local(), earliest);
            if (steps >= remainingSteps) throw new AgendaException(AgendaException.Reason.SIZE);
            remainingSteps -= (int) steps;
        }

        // Resolve wall times here so DST gaps do not consume COUNT and folds use the first offset.
        rule.setUntil(null);
        EventTime.Kind kind = first.value().kind;
        RecurrenceRuleIterator iterator = rule.iterator(wall(first.local(), kind));
        if (seek) iterator.fastForward(wall(earliest, kind));

        int occurrences = 1;
        while (iterator.hasNext()) {
            if (--remainingSteps < 0) throw new AgendaException(AgendaException.Reason.SIZE);
            LocalDateTime next = local(iterator.nextDateTime());
            if (!next.isAfter(first.local())) continue;
            if (kind != EventTime.Kind.DATE && effectiveZone.getRules().getValidOffsets(next).isEmpty()) continue;
            Time start = switch (kind) {
                case DATE -> new Time(EventTime.date(next.toLocalDate()), next, null);
                case FLOATING -> new Time(EventTime.floating(next), next, null);
                case INSTANT -> new Time(EventTime.at(next.atZone(effectiveZone).toInstant()), next, effectiveZone);
            };
            Instant instant = start.value().instant(zone);
            if (!instant.isBefore(until) || pastRuleEnd(ruleEnd, next, instant)) break;
            EventTime end = master.length().end(start, first.zone(), zone);
            addBase(series, visible, excluded, start, end);
            if (count != null && ++occurrences >= count) break;
        }
    }

    private static long seekSteps(RecurrenceRule rule, LocalDateTime start, LocalDateTime target) {
        ChronoUnit unit = switch (rule.getFreq()) {
            case YEARLY -> ChronoUnit.YEARS;
            case MONTHLY -> ChronoUnit.MONTHS;
            case WEEKLY -> ChronoUnit.WEEKS;
            case DAILY -> ChronoUnit.DAYS;
            case HOURLY -> ChronoUnit.HOURS;
            case MINUTELY -> ChronoUnit.MINUTES;
            case SECONDLY -> ChronoUnit.SECONDS;
        };
        // lib-recur can advance one frequency interval at a time, including the final partial interval.
        return unit.between(start, target) / rule.getInterval() + 1;
    }

    private static boolean pastRuleEnd(DateTime until, LocalDateTime wall, Instant instant) {
        if (until == null) return false;
        return until.isFloating() ? wall.isAfter(local(until)) : instant.isAfter(Instant.ofEpochMilli(until.getTimestamp()));
    }

    private static DateTime wall(LocalDateTime time, EventTime.Kind kind) {
        int month = time.getMonthValue() - 1;
        return kind == EventTime.Kind.DATE
                ? new DateTime(time.getYear(), month, time.getDayOfMonth())
                : new DateTime(time.getYear(), month, time.getDayOfMonth(), time.getHour(), time.getMinute(), time.getSecond());
    }

    private static LocalDateTime local(DateTime time) {
        return LocalDateTime.of(time.getYear(), time.getMonth() + 1, time.getDayOfMonth(),
                time.getHours(), time.getMinutes(), time.getSeconds());
    }
}
