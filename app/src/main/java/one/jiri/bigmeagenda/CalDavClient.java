package one.jiri.bigmeagenda;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import okhttp3.Credentials;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

public final class CalDavClient {
    public static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int BATCH_SIZE = 64;
    private static final String XML = "<?xml version=\"1.0\" encoding=\"utf-8\"?>";
    private final OkHttpClient client;

    public CalDavClient() { this(new OkHttpClient()); }

    CalDavClient(OkHttpClient client) {
        this.client = client.newBuilder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS).callTimeout(60, TimeUnit.SECONDS).build();
    }

    CalendarCache fetch(CalendarConfig config, CalendarCache cached) throws IOException {
        return fetch(HttpUrl.get(config.url), config.user, config.password, cached);
    }

    CalendarCache fetch(HttpUrl url, String user, String password, CalendarCache cached) throws IOException {
        Request.Builder request = new Request.Builder().url(url)
                .header("User-Agent", "BigmeAgenda/1.4 (Android; CalDAV)")
                .header("Authorization", Credentials.basic(user, password, StandardCharsets.UTF_8))
                .header("Accept", "application/xml, text/xml");
        List<DavXml.Item> tags = exchange(request, "PROPFIND", "0", propfind("<s:getctag/>"));
        String ctag = null;
        if (!tags.isEmpty()) {
            if (tags.size() != 1 || !href(url, tags.get(0).href()).equals(url.encodedPath())) throw DavXml.invalid();
            String tag = tags.get(0).ctag();
            if (tag != null && !tag.isEmpty()) ctag = tag;
        }
        if (cached != null && ctag != null && ctag.equals(cached.ctag())) return cached;

        Map<String, CalendarCache.Resource> previous = cached == null ? Map.of() : cached.resources();
        Map<String, CalendarCache.Resource> resources = new LinkedHashMap<>();
        Map<String, String> changed = new LinkedHashMap<>();
        Set<String> seen = new LinkedHashSet<>();
        int remainingBytes = CalendarCache.MAX_BYTES - CalendarCache.headerSize(url.toString(), user, ctag);
        boolean collectionFound = false;
        for (DavXml.Item item : exchange(request, "PROPFIND", "1", propfind("<d:resourcetype/><d:getetag/>"))) {
            String path = href(url, item.href());
            if (!seen.add(path)) throw DavXml.invalid();
            if (path.equals(url.encodedPath())) {
                if (!item.collection()) throw DavXml.invalid();
                collectionFound = true;
                continue;
            }
            if (item.collection()) continue;
            if (item.etag() == null || item.etag().isEmpty()) throw DavXml.invalid();
            if (resources.size() == CalendarCache.MAX_RESOURCES) throw new AgendaException(AgendaException.Reason.SIZE);
            CalendarCache.Resource old = previous.get(path);
            if (old != null && old.etag().equals(item.etag())) {
                remainingBytes = CalendarCache.admit(remainingBytes, path, old);
                resources.put(path, old);
            } else {
                resources.put(path, null);
                changed.put(path, item.etag());
            }
        }
        if (!collectionFound) throw DavXml.invalid();
        if (cached != null && changed.isEmpty() && resources.size() == previous.size() && Objects.equals(ctag, cached.ctag())) {
            return cached;
        }

        List<String> paths = new ArrayList<>(changed.keySet());
        for (int i = 0; i < paths.size(); i += BATCH_SIZE) {
            remainingBytes = multiget(request, url, paths.subList(i, Math.min(i + BATCH_SIZE, paths.size())),
                    resources, remainingBytes);
        }
        for (var entry : changed.entrySet()) {
            // A concurrent edit can make a multiget ETag newer than the listing.
            if (!entry.getValue().equals(resources.get(entry.getKey()).etag())) {
                ctag = null;
                break;
            }
        }
        return new CalendarCache(ctag, resources);
    }

    private int multiget(Request.Builder request, HttpUrl url, List<String> paths,
                         Map<String, CalendarCache.Resource> resources, int remainingBytes) throws IOException {
        List<DavXml.Item> items;
        try {
            items = exchange(request, "REPORT", "1", multigetBody(paths));
        } catch (AgendaException e) {
            if (e.reason != AgendaException.Reason.SIZE || paths.size() == 1) throw e;
            int middle = paths.size() / 2;
            int remaining = multiget(request, url, paths.subList(0, middle), resources, remainingBytes);
            return multiget(request, url, paths.subList(middle, paths.size()), resources, remaining);
        }
        Set<String> missing = new LinkedHashSet<>(paths);
        for (DavXml.Item item : items) {
            String path = href(url, item.href());
            if (!missing.remove(path) || item.collection() || item.etag() == null || item.etag().isEmpty()
                    || item.data() == null) throw DavXml.invalid();
            CalendarCache.Resource resource = new CalendarCache.Resource(item.etag(), item.data());
            remainingBytes = CalendarCache.admit(remainingBytes, path, resource);
            resources.put(path, resource);
        }
        if (!missing.isEmpty()) throw DavXml.invalid();
        return remainingBytes;
    }

    private static String href(HttpUrl collection, String href) throws AgendaException {
        HttpUrl target = collection.resolve(href);
        if (target == null || !collection.scheme().equals(target.scheme()) || !collection.host().equals(target.host())
                || collection.port() != target.port() || !target.username().isEmpty() || !target.password().isEmpty()
                || target.query() != null || target.fragment() != null) throw DavXml.invalid();
        String base = collection.encodedPath();
        String path = target.encodedPath();
        if (!path.startsWith(base)) throw DavXml.invalid();
        int slash = path.indexOf('/', base.length());
        if (slash != -1 && slash != path.length() - 1) throw DavXml.invalid();
        return path;
    }

    private List<DavXml.Item> exchange(Request.Builder request, String method, String depth, String xml) throws IOException {
        Request call = request.header("Depth", depth)
                .method(method, RequestBody.create(xml, MediaType.get("application/xml; charset=utf-8"))).build();
        try (Response response = client.newCall(call).execute()) {
            int code = response.code();
            if (code == 401 || code == 403) throw new AgendaException(AgendaException.Reason.AUTH);
            if (code >= 300 && code < 400) throw new AgendaException(AgendaException.Reason.REDIRECT);
            if (code == 413) throw new AgendaException(AgendaException.Reason.SIZE);
            if (code != 207) throw new AgendaException(AgendaException.Reason.HTTP, code == 429 || code >= 500);
            ResponseBody body = response.body();
            if (body == null) throw DavXml.invalid();
            if (body.contentLength() > MAX_BYTES) throw new AgendaException(AgendaException.Reason.SIZE);
            return DavXml.items(readBounded(body.byteStream()));
        }
    }

    private static String propfind(String properties) {
        return XML + "<d:propfind xmlns:d=\"" + DavXml.DAV + "\" xmlns:s=\"" + DavXml.CS + "\">"
                + "<d:prop>" + properties + "</d:prop></d:propfind>";
    }

    private static String multigetBody(List<String> paths) {
        StringBuilder xml = new StringBuilder(XML)
                .append("<c:calendar-multiget xmlns:d=\"").append(DavXml.DAV)
                .append("\" xmlns:c=\"").append(DavXml.CAL)
                .append("\"><d:prop><d:getetag/><c:calendar-data/></d:prop>");
        for (String path : paths) {
            xml.append("<d:href>").append(path.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")).append("</d:href>");
        }
        return xml.append("</c:calendar-multiget>").toString();
    }

    static byte[] readBounded(InputStream input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (out.size() + count > MAX_BYTES) throw new AgendaException(AgendaException.Reason.SIZE);
            out.write(buffer, 0, count);
        }
        return out.toByteArray();
    }
}
