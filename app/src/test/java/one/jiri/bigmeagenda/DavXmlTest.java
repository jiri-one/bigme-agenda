package one.jiri.bigmeagenda;

import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.Test;

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner.class)
@org.robolectric.annotation.Config(sdk = 34, manifest = org.robolectric.annotation.Config.NONE)
public class DavXmlTest {
    static String multistatus(String body) {
        return "<d:multistatus xmlns:d=\"DAV:\" xmlns:c=\"urn:ietf:params:xml:ns:caldav\""
                + " xmlns:s=\"http://calendarserver.org/ns/\">" + body + "</d:multistatus>";
    }

    static String response(String href, String propstats) {
        return "<d:response><d:href>" + href + "</d:href>" + propstats + "</d:response>";
    }

    static String propstat(String props, int code) {
        return "<d:propstat><d:prop>" + props + "</d:prop><d:status>HTTP/1.1 " + code + " Result</d:status></d:propstat>";
    }

    private static List<DavXml.Item> parse(String xml) throws AgendaException {
        return DavXml.items(xml.getBytes(StandardCharsets.UTF_8));
    }

    @Test public void acceptsNamespaceAliasesCdataAndEscapes() throws Exception {
        String props = "<d:getetag>W/&quot;42&quot;</d:getetag><c:calendar-data>A &amp; B <![CDATA[<C>]]></c:calendar-data>";
        String xml = multistatus(response("/synthetic.ics", propstat(props, 200)));
        DavXml.Item item = parse(xml.replace("d:", "x:").replace("xmlns:d", "xmlns:x")).get(0);
        assertEquals("A & B <C>", item.data());
        assertEquals("W/\"42\"", item.etag());
    }

    @Test public void acceptsMixedPropstatsForMissingOptionalProperties() throws Exception {
        String xml = multistatus(response("/calendar/", propstat("<d:resourcetype><d:collection/></d:resourcetype>", 200)
                + propstat("<s:getctag/>", 404)));
        DavXml.Item item = parse(xml).get(0);
        assertTrue(item.collection());
        assertNull(item.ctag());
    }

    @Test public void rejectsInvalidStatusesAndDuplicateProperties() {
        String href = "/synthetic.ics";
        for (String body : List.of(response(href, propstat("", 403)),
                response(href, "<d:status>HTTP/1.1 404 Missing</d:status>"),
                response(href, "<d:propstat><d:prop/></d:propstat>"), "<d:error/>",
                response(href, propstat("<d:getetag>a</d:getetag>", 200) + propstat("<d:getetag>b</d:getetag>", 200)))) {
            assertThrows(AgendaException.class, () -> parse(multistatus(body)));
        }
    }

    @Test public void rejectsDoctypeAndExternalOrInternalEntities() {
        String xml = multistatus(response("/synthetic.ics", propstat("<c:calendar-data>&missing;</c:calendar-data>", 200)));
        for (String dtd : List.of("<!DOCTYPE x SYSTEM 'https://invalid.example/no'>", "<!DOCTYPE x [<!ENTITY a SYSTEM 'file:///nonexistent'>]>",
                "<!DOCTYPE x [<!ENTITY a 'boom'><!ENTITY b '&a;&a;'>]>")) {
            assertThrows(AgendaException.class, () -> parse(dtd + xml));
        }
        assertThrows(AgendaException.class, () -> parse(xml));
    }

    @Test public void rejectsWrongRootTruncationAndExcessiveDepth() {
        assertThrows(AgendaException.class, () -> parse("<html/>"));
        assertThrows(AgendaException.class, () -> parse("<d:multistatus xmlns:d=\"DAV:\">"));
        assertThrows(AgendaException.class, () -> parse(multistatus("<d:x>".repeat(20) + "</d:x>".repeat(20))));
    }

    @Test public void boundsResponseBytes() {
        AgendaException error = assertThrows(AgendaException.class, () -> DavXml.items(new byte[CalDavClient.MAX_BYTES + 1]));
        assertEquals(AgendaException.Reason.SIZE, error.reason);
    }
}
