package one.jiri.bigmeagenda;

import static one.jiri.bigmeagenda.DavXmlTest.multistatus;
import static one.jiri.bigmeagenda.DavXmlTest.propstat;
import static one.jiri.bigmeagenda.DavXmlTest.response;
import static org.junit.Assert.*;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;
import okio.Buffer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner.class)
@org.robolectric.annotation.Config(sdk = 34, manifest = org.robolectric.annotation.Config.NONE)
public class CalDavClientTest {
    private MockWebServer server;
    private CalDavClient client;
    @Before public void setup() throws Exception {
        HeldCertificate certificate = new HeldCertificate.Builder().addSubjectAlternativeName("localhost").build();
        HandshakeCertificates serverTls = new HandshakeCertificates.Builder().heldCertificate(certificate).build();
        HandshakeCertificates clientTls = new HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate()).build();
        server = new MockWebServer(); server.useHttps(serverTls.sslSocketFactory(), false); server.start();
        client = new CalDavClient(new OkHttpClient.Builder().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager()).build());
    }
    @After public void cleanup() throws Exception { server.shutdown(); }
    private CalendarConfig config() throws Exception { return new CalendarConfig(server.url("/calendar/").toString(), "test", "synthetic"); }
    private void enqueue(String body) {
        server.enqueue(new MockResponse().setResponseCode(207).setBody(multistatus(body)));
    }

    private void ctag(String tag) {
        enqueue(response("/calendar/", tag == null ? propstat("<s:getctag/>", 404) : propstat("<s:getctag>" + tag + "</s:getctag>", 200)));
    }

    private void listing(String entries) {
        enqueue(response("/calendar/", propstat("<d:resourcetype><d:collection/></d:resourcetype>", 200)
                + propstat("<d:getetag/>", 404)) + entries);
    }

    private static String resource(String href, String etag, String data) {
        return response(href, propstat("<d:getetag>\"" + etag + "\"</d:getetag>"
                + (data == null ? "" : "<c:calendar-data>" + data + "</c:calendar-data>"), 200));
    }

    private String request(String method, String depth) throws Exception {
        RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(request);
        assertEquals("/calendar/", request.getPath());
        assertEquals(method, request.getMethod());
        assertEquals(depth, request.getHeader("Depth"));
        assertEquals("BigmeAgenda/1.4 (Android; CalDAV)", request.getHeader("User-Agent"));
        return request.getBody().readUtf8();
    }

    private CalendarCache cached(String tag) {
        return new CalendarCache(tag, Map.of(
                "/calendar/change.ics", new CalendarCache.Resource("\"old\"", "old"),
                "/calendar/keep.ics", new CalendarCache.Resource("\"same\"", "unchanged"),
                "/calendar/deleted.ics", new CalendarCache.Resource("\"gone\"", "deleted")));
    }

    @Test public void firstRefreshListsEvenIfServerSuppliesCtagThenUnchangedCtagSkipsListing() throws Exception {
        ctag("first");
        listing(resource("/calendar/one.ics", "1", null));
        enqueue(resource("/calendar/one.ics", "1", "raw"));
        CalendarCache cache = client.fetch(config(), null);
        assertEquals("first", cache.ctag());
        assertEquals(new CalendarCache.Resource("\"1\"", "raw"), cache.resources().get("/calendar/one.ics"));
        assertTrue(request("PROPFIND", "0").contains("<s:getctag/>"));
        assertTrue(request("PROPFIND", "1").contains("<d:getetag/>"));
        String body = request("REPORT", "1");
        assertTrue(body.contains("<c:calendar-multiget"));
        assertTrue(body.contains("<c:calendar-data/>"));
        assertTrue(body.contains("<d:href>/calendar/one.ics</d:href>"));

        ctag("first");
        assertSame(cache, client.fetch(config(), cache));
        assertTrue(request("PROPFIND", "0").contains("<s:getctag/>"));
        assertEquals(4, server.getRequestCount());
    }

    @Test public void changedEtagAndNewHrefAreFetchedAndDeletedHrefIsDropped() throws Exception {
        CalendarCache cache = cached("old-tag");
        ctag("new-tag");
        String newHref = "/calendar/new&amp;%C5%BE.ics";
        listing(resource("/calendar/keep.ics", "same", null) + resource("/calendar/change.ics", "new", null)
                + resource(server.url(newHref.replace("&amp;", "&")).toString().replace("&", "&amp;"), "added", null));
        enqueue(resource(newHref, "added", "new object") + resource("/calendar/change.ics", "new", "edited object"));
        CalendarCache updated = client.fetch(config(), cache);
        assertEquals("new-tag", updated.ctag());
        assertEquals(3, updated.resources().size());
        assertSame(cache.resources().get("/calendar/keep.ics"), updated.resources().get("/calendar/keep.ics"));
        assertEquals("edited object", updated.resources().get("/calendar/change.ics").data());
        assertEquals("new object", updated.resources().get("/calendar/new&%C5%BE.ics").data());
        assertFalse(updated.resources().containsKey("/calendar/deleted.ics"));
        request("PROPFIND", "0");
        request("PROPFIND", "1");
        String report = request("REPORT", "1");
        assertTrue(report.contains("<d:href>" + newHref + "</d:href>"));
        assertTrue(report.contains("<d:href>/calendar/change.ics</d:href>"));
        assertFalse(report.contains("keep.ics"));
        assertFalse(report.contains("deleted.ics"));
        assertEquals(3, server.getRequestCount());
    }

    @Test public void fallsBackToEtagsWhenCtagIsMissing() throws Exception {
        ctag(null);
        listing(resource("/calendar/one.ics", "one", null));
        CalendarCache cache = new CalendarCache(null,
                Map.of("/calendar/one.ics", new CalendarCache.Resource("\"one\"", "cached")));
        assertSame(cache, client.fetch(config(), cache));
        request("PROPFIND", "0");
        request("PROPFIND", "1");
        assertEquals(2, server.getRequestCount());
    }

    @Test public void splitsOversizedMultigetAndStillEnforcesTheLimitForOneObject() throws Exception {
        ctag("tag");
        listing(resource("/calendar/a.ics", "a", null) + resource("/calendar/b.ics", "b", null));
        String large = "x".repeat(CalDavClient.MAX_BYTES / 2 + 1);
        enqueue(resource("/calendar/a.ics", "a", large) + resource("/calendar/b.ics", "b", large));
        enqueue(resource("/calendar/a.ics", "a", large));
        enqueue(resource("/calendar/b.ics", "b", large));
        assertEquals(2, client.fetch(config(), null).resources().size());
        request("PROPFIND", "0");
        request("PROPFIND", "1");
        assertTrue(request("REPORT", "1").contains("</d:href><d:href>"));
        assertFalse(request("REPORT", "1").contains("b.ics"));
        assertFalse(request("REPORT", "1").contains("a.ics"));

        ctag("other");
        listing(resource("/calendar/a.ics", "a", null));
        enqueue(resource("/calendar/a.ics", "a", large + large));
        AgendaException error = assertThrows(AgendaException.class, () -> client.fetch(config(), null));
        assertEquals(AgendaException.Reason.SIZE, error.reason);
        assertEquals(8, server.getRequestCount());
    }

    @Test public void incompleteOrUnexpectedMultigetDoesNotReplaceTheCache() throws Exception {
        CalendarCache cache = cached("old-tag");
        for (String items : List.of("", resource("/calendar/change.ics", "changed", null), resource("/calendar/other.ics", "changed", "data"),
                resource("/calendar/change.ics", "changed", "a") + resource("/calendar/change.ics", "changed", "b"))) {
            ctag("new-tag");
            listing(resource("/calendar/change.ics", "changed", null));
            enqueue(items);
            assertEquals(AgendaException.Reason.XML, assertThrows(AgendaException.class, () -> client.fetch(config(), cache)).reason);
            assertEquals("old-tag", cache.ctag());
            assertEquals(3, cache.resources().size());
        }
    }

    @Test public void deletionRequiresSuccessfulCollectionTypeEvenWhenTheListingIsEmpty() throws Exception {
        CalendarCache old = cached("old");
        for (String type : List.of(propstat("<d:resourcetype><d:collection/></d:resourcetype><d:getetag/>", 404),
                propstat("<d:resourcetype/>", 200))) {
            ctag("new");
            enqueue(response("/calendar/", type));
            assertEquals(AgendaException.Reason.XML,
                    assertThrows(AgendaException.class, () -> client.fetch(config(), old)).reason);
            assertEquals("old", old.ctag());
            assertEquals(3, old.resources().size());
        }
        ctag("new");
        listing("");
        CalendarCache empty = client.fetch(config(), old);
        assertEquals("new", empty.ctag());
        assertTrue(empty.resources().isEmpty());
        assertEquals(6, server.getRequestCount());
    }

    @Test public void splitsHttp413AndKeepsTheEntirePreviousCacheIfASingleResourceStillFails() throws Exception {
        CalendarCache old = cached("old");
        String changed = "/calendar/change.ics", added = "/calendar/new.ics";
        for (boolean singleFails : new boolean[]{false, true}) {
            ctag("new");
            listing(resource(changed, "2", null) + resource(added, "1", null));
            server.enqueue(new MockResponse().setResponseCode(413));
            enqueue(resource(changed, "2", "edited"));
            if (singleFails) {
                server.enqueue(new MockResponse().setResponseCode(413));
                assertEquals(AgendaException.Reason.SIZE,
                        assertThrows(AgendaException.class, () -> client.fetch(config(), old)).reason);
                assertEquals("old", old.ctag());
                assertEquals("old", old.resources().get(changed).data());
                assertFalse(old.resources().containsKey(added));
            } else {
                enqueue(resource(added, "1", "added"));
                CalendarCache newer = client.fetch(config(), old);
                assertEquals("edited", newer.resources().get(changed).data());
                assertEquals("added", newer.resources().get(added).data());
            }
            request("PROPFIND", "0");
            request("PROPFIND", "1");
            assertTrue(request("REPORT", "1").contains("</d:href><d:href>"));
            assertFalse(request("REPORT", "1").contains(added));
            assertFalse(request("REPORT", "1").contains(changed));
        }
    }

    @Test public void stopsDownloadingWhenSuccessfulBatchesAndReusedResourcesExceedTheCollectionBudget() throws Exception {
        String data = "ž".repeat(CalDavClient.MAX_BYTES * 3 / 8);
        Map<String, CalendarCache.Resource> retained = new LinkedHashMap<>();
        StringBuilder entries = new StringBuilder();
        int retainedCount = CalendarCache.MAX_BYTES / (CalDavClient.MAX_BYTES * 3 / 4) - 1;
        for (int i = 0; i < retainedCount; i++) {
            String path = "/calendar/old-" + i + ".ics";
            retained.put(path, new CalendarCache.Resource("\"1\"", data));
            entries.append(resource(path, "1", null));
        }
        CalendarCache old = new CalendarCache("old", retained);
        String a = "/calendar/a.ics", b = "/calendar/b.ics", c = "/calendar/c.ics";
        ctag("new");
        listing(entries + resource(a, "1", null) + resource(b, "1", null) + resource(c, "1", null));
        String oversized = "x".repeat(CalDavClient.MAX_BYTES + 1);
        enqueue(oversized);
        enqueue(resource(a, "1", data));
        enqueue(oversized);
        enqueue(resource(b, "1", data));
        enqueue(resource(c, "1", data));

        assertEquals(AgendaException.Reason.SIZE,
                assertThrows(AgendaException.class, () -> client.fetch(config(), old)).reason);
        assertEquals(6, server.getRequestCount());
        assertEquals("old", old.ctag());
        assertEquals(retained, old.resources());
    }

    @Test public void leavesEmptyCalendarDataForTheResourceParser() throws Exception {
        ctag("tag");
        listing(resource("/calendar/empty.ics", "empty", null));
        enqueue(resource("/calendar/empty.ics", "empty", ""));
        CalendarCache cache = client.fetch(config(), null);
        assertEquals("", cache.resources().get("/calendar/empty.ics").data());
    }

    @Test public void editDuringMultigetInvalidatesCtagUntilNextListing() throws Exception {
        ctag("old-tag");
        listing(resource("/calendar/one.ics", "old", null));
        enqueue(resource("/calendar/one.ics", "newer", "updated while syncing"));
        CalendarCache cache = client.fetch(config(), null);
        assertNull(cache.ctag());
        assertEquals("\"newer\"", cache.resources().get("/calendar/one.ics").etag());
    }

    @Test public void redirectsNeverForwardCredentialsOrGenerateFollowUpRequests() throws Exception {
        try (MockWebServer other = new MockWebServer()) {
            other.start();
            for (String target : new String[]{other.url("/other/").toString(), server.url("/other/").toString()}) {
                server.enqueue(new MockResponse().setResponseCode(307).setHeader("Location", target));
                AgendaException error = assertThrows(AgendaException.class, () -> client.fetch(config(), null));
                assertEquals(AgendaException.Reason.REDIRECT, error.reason);
            }
            assertEquals(0, other.getRequestCount()); assertEquals(2, server.getRequestCount());
        }
    }
    @Test public void reportsAuthAndNon207FailuresWithoutLeakingBody() throws Exception {
        for (int status : new int[]{200, 401, 403, 429, 500, 503}) {
            server.enqueue(new MockResponse().setResponseCode(status).setBody("synthetic private server error"));
            AgendaException error = assertThrows(AgendaException.class, () -> client.fetch(config(), null));
            assertFalse(error.getMessage().contains("private"));
            assertEquals(status == 429 || status >= 500, error.retryable);
        }
    }
    @Test public void refusesCompressedResponseOverLimitAfterDecompression() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) { gzip.write(new byte[CalDavClient.MAX_BYTES + 1]); }
        server.enqueue(new MockResponse().setResponseCode(207).setHeader("Content-Encoding", "gzip").setBody(new Buffer().write(bytes.toByteArray())));
        AgendaException error = assertThrows(AgendaException.class, () -> client.fetch(config(), null));
        assertEquals(AgendaException.Reason.SIZE, error.reason);
    }
    @Test public void responseSizeBoundaryIncludesLastByte() throws Exception {
        assertEquals(CalDavClient.MAX_BYTES, CalDavClient.readBounded(new ByteArrayInputStream(new byte[CalDavClient.MAX_BYTES])).length);
        assertThrows(AgendaException.class, () -> CalDavClient.readBounded(new ByteArrayInputStream(new byte[CalDavClient.MAX_BYTES + 1])));
    }
    @Test public void defaultClientRejectsUntrustedCertificates() throws Exception {
        assertThrows(java.io.IOException.class, () -> new CalDavClient().fetch(config(), null));
        assertEquals(0, server.getRequestCount());
    }
    @Test public void configRejectsCleartextCredentialsQueriesAndNonCollectionPaths() {
        for (String url : new String[]{"http://example.test/calendar/", "https://name:secret@example.test/calendar/",
                "https://example.test/calendar/?token=synthetic", "https://example.test/event.ics", "https://example.test/calendar/#fragment"}) {
            assertThrows(AgendaException.class, () -> new CalendarConfig(url, "jiri", "synthetic"));
        }
    }
}
