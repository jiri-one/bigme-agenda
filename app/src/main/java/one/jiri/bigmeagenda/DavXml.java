package one.jiri.bigmeagenda;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

final class DavXml {
    static final String DAV = "DAV:";
    static final String CAL = "urn:ietf:params:xml:ns:caldav";
    static final String CS = "http://calendarserver.org/ns/";
    private static final Pattern STATUS = Pattern.compile("HTTP/\\d(?:\\.\\d)? ([0-9]{3})(?: .*|$)");

    private DavXml() {}

    record Item(String href, String ctag, String etag, boolean collection, String data) {}

    static List<Item> items(byte[] xml) throws AgendaException {
        if (xml.length > CalDavClient.MAX_BYTES) throw new AgendaException(AgendaException.Reason.SIZE);
        try {
            XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
            factory.setNamespaceAware(true);
            XmlPullParser parser = factory.newPullParser();
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false);
            parser.setInput(new ByteArrayInputStream(xml), null);
            List<Item> items = new ArrayList<>();
            List<Node> stack = new ArrayList<>();
            boolean rootSeen = false;
            for (int token = parser.nextToken(); token != XmlPullParser.END_DOCUMENT; token = parser.nextToken()) {
                if (token == XmlPullParser.DOCDECL || (token == XmlPullParser.ENTITY_REF && parser.getText() == null)) throw invalid();
                if (token == XmlPullParser.START_TAG) {
                    if (stack.size() >= 16) throw invalid();
                    Node node = new Node(parser.getNamespace(), parser.getName());
                    if (node.is(DAV, "error")) throw invalid();
                    if (stack.isEmpty()) {
                        if (rootSeen || !node.is(DAV, "multistatus")) throw invalid();
                        rootSeen = true;
                    } else if (stack.size() > 1) {
                        stack.get(stack.size() - 1).children.add(node);
                    }
                    stack.add(node);
                } else if (token == XmlPullParser.END_TAG) {
                    Node node = stack.remove(stack.size() - 1);
                    if (stack.isEmpty() && !node.text.toString().trim().isEmpty()) throw invalid();
                    if (stack.size() != 1 || node.is(DAV, "responsedescription")) continue;
                    if (!node.is(DAV, "response")) throw invalid();
                    if (items.size() >= CalendarCache.MAX_RESOURCES + 1) throw new AgendaException(AgendaException.Reason.SIZE);
                    items.add(item(node));
                } else if (token == XmlPullParser.TEXT || token == XmlPullParser.CDSECT || token == XmlPullParser.ENTITY_REF) {
                    if (!stack.isEmpty()) stack.get(stack.size() - 1).text.append(parser.getText());
                }
            }
            if (!rootSeen || !stack.isEmpty()) throw invalid();
            return items;
        } catch (AgendaException e) {
            throw e;
        } catch (Exception e) {
            throw invalid();
        }
    }

    private static Item item(Node response) throws AgendaException {
        Node href = response.one(DAV, "href");
        if (href == null || href.value().trim().isEmpty()) throw invalid();
        Node status = response.one(DAV, "status");
        if (status != null && status(status) != 200) throw invalid();
        Node properties = new Node(DAV, "prop");
        boolean reported = false;
        for (Node part : response.children) {
            if (!part.is(DAV, "propstat")) continue;
            int code = status(part.one(DAV, "status"));
            Node prop = part.one(DAV, "prop");
            if (prop == null || (code != 200 && code != 404)) throw invalid();
            reported = true;
            if (code == 200) properties.children.addAll(prop.children);
        }
        if (!reported) throw invalid();
        Node type = properties.one(DAV, "resourcetype");
        Node ctag = properties.one(CS, "getctag");
        Node etag = properties.one(DAV, "getetag");
        Node data = properties.one(CAL, "calendar-data");
        return new Item(href.value().trim(), ctag == null ? null : ctag.value().trim(),
                etag == null ? null : etag.value().trim(), type != null && type.one(DAV, "collection") != null,
                data == null ? null : data.value());
    }

    private static int status(Node node) throws AgendaException {
        if (node == null) throw invalid();
        Matcher matcher = STATUS.matcher(node.value().trim());
        if (!matcher.matches()) throw invalid();
        return Integer.parseInt(matcher.group(1));
    }

    static AgendaException invalid() { return new AgendaException(AgendaException.Reason.XML); }

    private static final class Node {
        final String ns, name;
        final StringBuilder text = new StringBuilder();
        final List<Node> children = new ArrayList<>();

        Node(String ns, String name) { this.ns = ns; this.name = name; }

        boolean is(String ns, String name) { return ns.equals(this.ns) && name.equals(this.name); }

        String value() throws AgendaException {
            if (!children.isEmpty()) throw invalid();
            return text.toString();
        }

        Node one(String ns, String name) throws AgendaException {
            Node result = null;
            for (Node child : children) {
                if (!child.is(ns, name)) continue;
                if (result != null) throw invalid();
                result = child;
            }
            return result;
        }
    }
}
