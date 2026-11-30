package one.jiri.bigmeagenda;

import static org.junit.Assert.*;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class IcsParserTest {
    private final ZoneId prague = ZoneId.of("Europe/Prague");
    static String calendar(String events) { return "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//BigmeAgenda Tests//CS\r\n" + events + "END:VCALENDAR\r\n"; }
    static String event(String uid, String body) { return "BEGIN:VEVENT\r\nUID:" + uid + "\r\nDTSTAMP:20261101T080000Z\r\n" + body + "END:VEVENT\r\n"; }
    private List<AgendaEvent> parse(String source) throws Exception { return parseCalendars(List.of(calendar(source))); }
    private List<AgendaEvent> parseCalendars(List<String> calendars) throws Exception {
        return new IcsParser().parse(calendars, prague, Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2027-01-01T00:00:00Z")).events();
    }
    @Test public void unfoldsAndUnescapesCzechTitle() throws Exception {
        AgendaEvent event = parse(event("1", "DTSTART:20261103T080000Z\r\nSUMMARY:Porada\\, plán\\; podzim\\nDruhý "+
                "\r\n řádek\\\\konec\r\n")).get(0);
        assertEquals("Porada, plán; podzim Druhý řádek\\konec", event.title);
        assertEquals(Instant.parse("2026-11-03T08:00:00Z"), event.start.instant(prague));
    }
    @Test public void floatingTimesFollowDisplayZone() throws Exception {
        AgendaEvent event = parse(event("f", "DTSTART:20261103T090000\r\nDURATION:PT1H\r\n")).get(0);
        assertEquals(EventTime.Kind.FLOATING, event.start.kind);
        assertEquals(Instant.parse("2026-11-03T08:00:00Z"), event.start.instant(prague));
        assertEquals(Instant.parse("2026-11-03T14:00:00Z"), event.start.instant(ZoneId.of("America/New_York")));
    }
    @Test public void ianaZonePreservesDstAndIgnoresDeviceZone() throws Exception {
        AgendaEvent event = parse(event("z", "DTSTART;TZID=Europe/Prague:20260328T120000\r\nDURATION:P1D\r\n")).get(0);
        assertEquals(Instant.parse("2026-03-28T11:00:00Z"), event.start.instant(ZoneId.of("America/New_York")));
        assertEquals(Instant.parse("2026-03-29T10:00:00Z"), event.end.instant(prague));
    }
    @Test public void unknownTzidFallsBackToDeviceZoneAcrossDst() throws Exception {
        String zone = "BEGIN:VTIMEZONE\r\nTZID:Custom/Test\r\nBEGIN:STANDARD\r\nDTSTART:19700101T000000\r\n"
                + "TZOFFSETFROM:+0230\r\nTZOFFSETTO:+0230\r\nEND:STANDARD\r\nEND:VTIMEZONE\r\n";
        String source = calendar(zone + event("z", "DTSTART;TZID=Custom/Test:20260328T120000\r\n"
                + "RRULE:FREQ=DAILY;UNTIL=20260329T100000Z\r\n"));
        IcsParser.Result result = new IcsParser().parse(List.of(source), prague,
                Instant.parse("2026-03-27T00:00:00Z"), Instant.parse("2026-04-03T00:00:00Z"));
        assertEquals(0, result.skipped());
        assertEquals(List.of("2026-03-28T11:00:00Z", "2026-03-29T10:00:00Z"),
                result.events().stream().map(e -> e.start.value).toList());
    }

    @Test(timeout = 2000) public void doesNotExpandEmbeddedTimezoneRules() throws Exception {
        for (String begin : List.of("BEGIN:VTIMEZONE", "begin:vtimezone", "BE\r\n GIN:VTIMEZONE", "BEGIN:VTI\r\n MEZONE")) {
            String zone = begin + "\r\nTZID:Europe/Prague\r\nBEGIN:STANDARD\r\nDTSTART:20260101T000000\r\n"
                    + "TZOFFSETFROM:+0000\r\nTZOFFSETTO:+0000\r\nRRULE:FREQ=SECONDLY\r\nEND:STANDARD\r\nEND:VTIMEZONE\r\n";
            List<AgendaEvent> events = parse(zone + event("z", "DTSTART;TZID=Europe/Prague:20261103T080000\r\n"));
            assertEquals(Instant.parse("2026-11-03T07:00:00Z"), events.get(0).start.instant(prague));
        }
    }
    @Test public void timezoneWordsInEventTextAreHarmless() throws Exception {
        AgendaEvent event = parse(event("text", "DTSTART:20261103T080000Z\r\nSUMMARY:BEGIN:VTIMEZONE\r\n")).get(0);
        assertEquals("BEGIN:VTIMEZONE", event.title);
    }
    @Test public void allDayEndIsExclusiveAndDefaultIsOneDay() throws Exception {
        List<AgendaEvent> events = parse(event("a", "DTSTART;VALUE=DATE:20261103\r\nDTEND;VALUE=DATE:20261105\r\n")
                + event("b", "DTSTART;VALUE=DATE:20261104\r\n"));
        assertEquals("2026-11-05", events.get(0).end.value);
        assertTrue(events.get(0).allDay());
        assertEquals(EventTime.date(LocalDate.of(2026,11,5)).value, events.get(1).end.value);
    }
    @Test public void resourceWithFirstOccurrenceAndDetachedInstance() throws Exception {
        List<AgendaEvent> events = parse(event("series", "DTSTART:20261103T080000Z\r\nDURATION:PT1H\r\n")
                + event("series", "DTSTART:20261104T080000Z\r\nRECURRENCE-ID:20261104T080000Z\r\nDURATION:PT1H\r\n"));
        assertEquals(2, events.size());
    }
    @Test public void movedExceptionReplacesOriginalAndCancelledOccurrenceDisappears() throws Exception {
        List<AgendaEvent> events = parse(event("s", "DTSTART:20261103T080000Z\r\nSUMMARY:Original\r\n")
                + event("s", "RECURRENCE-ID:20261103T080000Z\r\nDTSTART:20261103T100000Z\r\nSEQUENCE:2\r\nSUMMARY:Přesun\r\n")
                + event("s", "DTSTART:20261104T080000Z\r\nRECURRENCE-ID:20261104T080000Z\r\n")
                + event("s", "RECURRENCE-ID:20261104T080000Z\r\nSTATUS:CANCELLED\r\nSEQUENCE:1\r\n"));
        assertEquals(1, events.size()); assertEquals("Přesun", events.get(0).title);
        assertEquals(Instant.parse("2026-11-03T10:00:00Z"), events.get(0).start.instant(prague));
    }
    @Test public void deduplicatesUidAndActualStartAcrossResources() throws Exception {
        String first = calendar(event("s", "DTSTART:20261103T080000Z\r\nSUMMARY:Staré\r\n"));
        String newer = calendar(event("s", "DTSTART:20261103T080000Z\r\nSEQUENCE:2\r\nSUMMARY:Nové\r\n"));
        List<AgendaEvent> events = parseCalendars(List.of(first, newer, newer));
        assertEquals(1, events.size()); assertEquals("Nové", events.get(0).title);
    }
    @Test public void movedOccurrenceCanShareStartWithAnotherOccurrence() throws Exception {
        List<AgendaEvent> events = parse(event("series", "RECURRENCE-ID:20261103T080000Z\r\nDTSTART:20261104T080000Z\r\nSUMMARY:Přesunuté úterý\r\n")
                + event("series", "RECURRENCE-ID:20261104T080000Z\r\nDTSTART:20261104T080000Z\r\nSUMMARY:Běžná středa\r\n"));
        assertEquals(2, events.size());
        assertEquals("Přesunuté úterý", events.get(0).title);
        assertEquals("Běžná středa", events.get(1).title);
        assertEquals(events.get(0).start.value, events.get(1).start.value);
    }
    @Test public void unrelatedEventsAtSameTimeRemainSeparate() throws Exception {
        assertEquals(2, parse(event("a", "DTSTART:20261103T080000Z\r\n") + event("b", "DTSTART:20261103T080000Z\r\n")).size());
    }
    @Test public void skipsEachPoisonedHistoricalResourceAndStillPlansTheWeek() throws Exception {
        String historical = "DTSTART:20000101T080000Z\r\n";
        List<String> resources = new ArrayList<>();
        resources.add(calendar(event("range", historical + "RECURRENCE-ID;RANGE=THISANDFUTURE:20000101T080000Z\r\n")));
        resources.add(calendar(event("exrule", historical + "EXRULE:FREQ=DAILY\r\n")));
        resources.add(calendar(event("duration", historical + "DTEND:20000101T090000Z\r\nDURATION:PT1H\r\n")));
        resources.add(calendar(event("missing", historical).replace("UID:missing\r\n", "")));
        resources.add(calendar(event("warning", historical + "RDATE:bad,20000102T080000Z\r\n")));
        for (String invalid : List.of("RRULE:FREQ=DAILY", "EXDATE:20000101T080000Z", "RDATE:20000102T080000Z")) {
            resources.add(calendar(event("override", historical + "RECURRENCE-ID:20000101T080000Z\r\n" + invalid + "\r\n")));
        }
        resources.add(calendar(event("syntax", historical + "RDATE;VALUE=DATE-TIME\r\n")));
        resources.add(calendar(event("malformed", "DTSTART:20000230T080000Z\r\n")));
        resources.add("BEGIN:VCALENDAR\nBEGIN:VEVENT\n");
        resources.add(RecurrenceTest.fixture("weekly"));
        resources.add(RecurrenceTest.fixture("rdate-only"));

        Instant from = Instant.parse("2026-11-01T23:00:00Z"), until = Instant.parse("2026-11-08T23:00:00Z");
        IcsParser.Result result = new IcsParser().parse(resources, prague, from, until);
        assertEquals(11, result.skipped());
        assertEquals(List.of("Moved meeting", "Retitled meeting", "Weekly series", "Extra appointment"),
                result.events().stream().map(e -> e.title).toList());
        AgendaSnapshot snapshot = new AgendaSnapshot(from, until, result.events(), result.skipped());
        AgendaPlan plan = AgendaPlan.create(snapshot, from, prague, (text, style) -> 42);
        assertTrue(plan.blocks.stream().anyMatch(block -> block.text.equals("11 událostí nelze zobrazit")));
        assertTrue(plan.blocks.stream().anyMatch(block -> block.text.equals("Moved meeting")));
    }

    @Test public void ignoresWarningsOnUnusedPropertiesAndSilentlyIgnoresTasks() throws Exception {
        String task = calendar("BEGIN:VTODO\r\nUID:todo\r\nDTSTAMP:20261101T080000Z\r\nEND:VTODO\r\n");
        String good = calendar(event("good", "DTSTART:20261103T080000Z\r\nGEO:broken\r\nSUMMARY:Porada\r\n"
                + "BEGIN:VALARM\r\nDURATION:broken\r\nEND:VALARM\r\n"));
        Instant from = Instant.parse("2026-11-02T00:00:00Z"), until = Instant.parse("2026-11-09T00:00:00Z");
        IcsParser.Result result = new IcsParser().parse(List.of(task, good), prague, from, until);
        assertEquals(0, result.skipped());
        assertEquals("Porada", result.events().get(0).title);
    }

    @Test public void rejectsWholeResourceWhenAnOverrideCannotBeParsed() {
        String source = calendar(event("same", "DTSTART:20261103T080000Z\r\nSUMMARY:Invalid series\r\n")
                + event("same", "DTSTART:20261104T080000Z\r\nRECURRENCE-ID:broken\r\n"));
        IcsParser.Result result = new IcsParser().parse(List.of(source), prague,
                Instant.parse("2026-11-02T00:00:00Z"), Instant.parse("2026-11-09T00:00:00Z"));
        assertEquals(1, result.skipped());
        assertTrue(result.events().isEmpty());
    }

    @Test public void zeroDurationHasNoInventedHour() throws Exception {
        AgendaEvent event = parse(event("point", "DTSTART:20261103T080000Z\r\n")).get(0);
        assertEquals(event.start.value, event.end.value);
    }
}
