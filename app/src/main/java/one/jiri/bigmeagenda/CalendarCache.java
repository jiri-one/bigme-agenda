package one.jiri.bigmeagenda;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

record CalendarCache(String ctag, Map<String, CalendarCache.Resource> resources) {
    static final int MAX_RESOURCES = 20_000;
    static final int MAX_BYTES = 32 * 1024 * 1024;

    record Resource(String etag, String data) {}

    CalendarCache {
        resources = Collections.unmodifiableMap(new LinkedHashMap<>(resources));
    }

    byte[] encodeIfFits(CalendarConfig config) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeInt(1);
            out.writeUTF(config.url);
            out.writeUTF(config.user);
            write(out, ctag == null ? "" : ctag);
            out.writeInt(resources.size());
            for (var entry : resources.entrySet()) {
                write(out, entry.getKey());
                write(out, entry.getValue().etag());
                write(out, entry.getValue().data());
                if (buffer.size() > MAX_BYTES) return null;
            }
        }
        return buffer.toByteArray();
    }

    static CalendarCache decode(CalendarConfig config, byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readInt() != 1) throw new IOException("calendar cache version");
            String url = in.readUTF();
            String user = in.readUTF();
            if (!url.equals(config.url) || !user.equals(config.user)) return null;
            String ctag = read(in);
            int count = in.readInt();
            if (count < 0 || count > MAX_RESOURCES) throw new IOException("calendar cache count");
            Map<String, Resource> resources = new LinkedHashMap<>();
            for (int i = 0; i < count; i++) {
                String path = read(in);
                Resource resource = new Resource(read(in), read(in));
                if (resources.putIfAbsent(path, resource) != null) throw new IOException("calendar cache duplicate");
            }
            if (in.read() != -1) throw new IOException("calendar cache trailing data");
            return new CalendarCache(ctag.isEmpty() ? null : ctag, resources);
        }
    }

    private static void write(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String read(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size < 0 || size > CalDavClient.MAX_BYTES || size > in.available()) throw new IOException("calendar cache field size");
        byte[] bytes = new byte[size];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
