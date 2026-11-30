package one.jiri.bigmeagenda;

import static one.jiri.bigmeagenda.IcsParserTest.calendar;
import static one.jiri.bigmeagenda.IcsParserTest.event;
import static org.junit.Assert.*;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class RecurrenceTest {
    private static final ZoneId PRAGUE = ZoneId.of("Europe/Prague");

    static String fixture(String name) throws Exception {
        try (InputStream input = RecurrenceTest.class.getResourceAsStream("/recurrence/" + name + ".ics")) {
            assertNotNull(input);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private List<AgendaEvent> parse(List<String> resources, String from, String until) throws Exception {
        IcsParser.Result result = new IcsParser().parse(resources, PRAGUE, Instant.parse(from), Instant.parse(until));
        assertEquals(0, result.skipped());
        return result.events();
    }

    private static List<String> starts(List<AgendaEvent> events) {
        return events.stream().map(event -> event.start.value).toList();
    }

    @Test public void weeklyOverridesAndRdatesFromKashCal() throws Exception {
        List<AgendaEvent> events = parse(List.of(fixture("weekly"), fixture("rdate-only")),
                "2026-11-01T23:00:00Z", "2026-11-08T23:00:00Z");
        assertEquals(List.of("Moved meeting", "Retitled meeting", "Weekly series", "Extra appointment"),
                events.stream().map(event -> event.title).toList());
        assertEquals(List.of("2026-11-03T17:00:00Z", "2026-11-04T10:00:00Z",
                "2026-11-07T10:00:00Z", "2026-11-08T09:00:00Z"), starts(events));
    }

    @Test public void movedOccurrencesUseActualWindowEvenWhenOriginalIsExcluded() throws Exception {
        String source = calendar(event("s", "DTSTART:20261102T100000Z\r\nRRULE:FREQ=WEEKLY;COUNT=3\r\n"
                + "EXDATE:20261102T100000Z\r\nSUMMARY:Original\r\n")
                + event("s", "RECURRENCE-ID:20261102T100000Z\r\nDTSTART:20261110T170000Z\r\nSUMMARY:Moved in\r\n")
                + event("s", "RECURRENCE-ID:20261109T100000Z\r\nDTSTART:20261120T170000Z\r\nSUMMARY:Moved out\r\n"));
        List<AgendaEvent> events = parse(List.of(source), "2026-11-09T00:00:00Z", "2026-11-16T00:00:00Z");
        assertEquals(List.of("2026-11-10T17:00:00Z"), starts(events));
        assertEquals("Moved in", events.get(0).title);
    }

    @Test public void allDayDatesAndExclusiveMultiDayEnds() throws Exception {
        String source = calendar(event("s", "DTSTART;VALUE=DATE:20261031\r\nDTEND;VALUE=DATE:20261103\r\n"
                + "RRULE:FREQ=WEEKLY;UNTIL=20261107\r\nRDATE;VALUE=DATE:20261105,20261106\r\n"
                + "EXDATE;VALUE=DATE:20261106\r\n")
                + event("s", "RECURRENCE-ID;VALUE=DATE:20261107\r\nDTSTART;VALUE=DATE:20261108\r\n"
                + "DTEND;VALUE=DATE:20261109\r\n"));
        List<AgendaEvent> events = parse(List.of(source), "2026-11-01T23:00:00Z", "2026-11-08T23:00:00Z");
        assertEquals(List.of("2026-10-31", "2026-11-05", "2026-11-08"), starts(events));
        assertEquals(List.of("2026-11-03", "2026-11-08", "2026-11-09"), events.stream().map(e -> e.end.value).toList());
        assertTrue(events.stream().allMatch(AgendaEvent::allDay));
    }

    @Test public void namedTimeZoneUsesWallClockAndSkipsDstGapWithoutSpendingCount() throws Exception {
        List<AgendaEvent> events = parse(List.of(fixture("prague")), "2026-03-27T00:00:00Z", "2026-04-02T00:00:00Z");
        assertEquals(List.of("2026-03-27T01:30:00Z", "2026-03-28T01:30:00Z",
                "2026-03-30T00:30:00Z", "2026-03-31T00:30:00Z"), starts(events));
        assertEquals(Instant.parse("2026-03-29T01:30:00Z"), events.get(1).end.instant(PRAGUE));
    }

    @Test public void utcUntilAndRecurrenceIdMatchFirstOffsetOfDstFold() throws Exception {
        String source = calendar(event("s", "DTSTART;TZID=Europe/Prague:20261024T023000\r\n"
                + "RRULE:FREQ=DAILY;UNTIL=20261025T003000Z\r\nSUMMARY:Master\r\n")
                + event("s", "RECURRENCE-ID:20261025T003000Z\r\nDTSTART;TZID=Europe/Prague:20261025T023000\r\n"
                + "SUMMARY:Retitled\r\n"));
        List<AgendaEvent> events = parse(List.of(source), "2026-10-23T00:00:00Z", "2026-10-27T00:00:00Z");
        assertEquals(List.of("2026-10-24T00:30:00Z", "2026-10-25T00:30:00Z"), starts(events));
        assertEquals("Retitled", events.get(1).title);
    }

    @Test public void recurringDtendKeepsExactDurationAcrossDst() throws Exception {
        String source = calendar(event("s", "DTSTART;TZID=Europe/Prague:20260321T120000\r\n"
                + "DTEND;TZID=Europe/Prague:20260322T120000\r\nRRULE:FREQ=WEEKLY;COUNT=2\r\n"));
        List<AgendaEvent> events = parse(List.of(source), "2026-03-29T09:59:59Z", "2026-04-01T00:00:00Z");
        assertEquals(List.of("2026-03-28T11:00:00Z"), starts(events));
        assertEquals("2026-03-29T11:00:00Z", events.get(0).end.value);
    }

    @Test public void floatingOccurrencesUseDeviceZoneForExactHoursAcrossDst() throws Exception {
        String source = calendar(event("s", "DTSTART:20260322T013000\r\nDURATION:PT2H\r\nRRULE:FREQ=WEEKLY;COUNT=2\r\n"));
        List<AgendaEvent> events = parse(List.of(source), "2026-03-28T00:00:00Z", "2026-03-30T00:00:00Z");
        assertEquals(List.of("2026-03-29T01:30"), starts(events));
        assertEquals("2026-03-29T04:30", events.get(0).end.value);
    }

    @Test public void rdatePeriodCanChangeDurationAndExactEndsAreExclusive() throws Exception {
        String source = calendar(event("s", "DTSTART:20261101T090000Z\r\nDURATION:PT8H\r\n"
                + "RRULE:FREQ=DAILY;COUNT=3\r\nRDATE;VALUE=PERIOD:20261102T090000Z/PT1H,20261103T090000Z/20261103T110000Z\r\n"));
        List<AgendaEvent> events = parse(List.of(source), "2026-11-02T10:00:00Z", "2026-11-04T00:00:00Z");
        assertEquals(List.of("2026-11-03T09:00:00Z"), starts(events));
        assertEquals("2026-11-03T11:00:00Z", events.get(0).end.value);
    }

    @Test public void boundsDenseAndHistoricalRulesWithoutTakingStepsFromOtherSeries() {
        List<String> resources = new ArrayList<>();
        for (String rule : List.of("FREQ=DAILY;INTERVAL=0", "FREQ=DAILY;COUNT=2;UNTIL=20261103T100000Z",
                "FREQ=DAILY;UNTIL=20260230T100000Z", "FREQ=SECONDLY")) {
            resources.add(calendar(event("s", "DTSTART:20261102T100000Z\r\nRRULE:" + rule + "\r\n")));
        }
        resources.add(calendar(event("old", "DTSTART:20000101T100000Z\r\nRRULE:FREQ=SECONDLY;COUNT=200000\r\n")));
        resources.add(calendar(event("valid", "DTSTART:20261102T100000Z\r\nRRULE:FREQ=DAILY;COUNT=2\r\n")));
        IcsParser.Result result = new IcsParser().parse(resources, PRAGUE, Instant.parse("2026-11-02T00:00:00Z"),
                Instant.parse("2026-11-09T00:00:00Z"));
        assertEquals(5, result.skipped());
        assertEquals(List.of("2026-11-02T10:00:00Z", "2026-11-03T10:00:00Z"), starts(result.events()));
    }

    @Test public void chargesHistoricalSeekForASparseRuleWithoutCount() {
        String historical = calendar(event("old", "DTSTART:20260101T090000Z\r\n"
                + "RRULE:FREQ=MINUTELY;BYHOUR=9;BYMINUTE=0\r\n"));
        String upcoming = calendar(event("valid", "DTSTART:20261102T100000Z\r\n"));
        IcsParser.Result result = new IcsParser().parse(List.of(historical, upcoming), PRAGUE,
                Instant.parse("2026-11-02T00:00:00Z"), Instant.parse("2026-11-09T00:00:00Z"));
        assertEquals(1, result.skipped());
        assertEquals(List.of("2026-11-02T10:00:00Z"), starts(result.events()));
    }

    @Test public void preservesTheIntervalPhaseWhenSeekingWithinBudget() throws Exception {
        String source = calendar(event("phased", "DTSTART:20261101T012345Z\r\nRRULE:FREQ=HOURLY;INTERVAL=7\r\n"));
        assertEquals(List.of("2026-11-08T01:23:45Z", "2026-11-08T08:23:45Z", "2026-11-08T15:23:45Z",
                "2026-11-08T22:23:45Z"), starts(parse(List.of(source), "2026-11-08T00:00:00Z", "2026-11-09T00:00:00Z")));
    }
}
