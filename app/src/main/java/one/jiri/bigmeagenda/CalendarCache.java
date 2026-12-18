package one.jiri.bigmeagenda;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import okio.Utf8;

record CalendarCache(String ctag, Map<String, CalendarCache.Resource> resources) {
    static final int MAX_RESOURCES = 20_000;
    static final int MAX_BYTES = 8 * 1024 * 1024;

    record Resource(String etag, String data) {}

    CalendarCache {
        resources = Collections.unmodifiableMap(new LinkedHashMap<>(resources));
    }

    byte[] encode(CalendarConfig config) throws IOException {
        if (resources.size() > MAX_RESOURCES) throw new AgendaException(AgendaException.Reason.SIZE);
        int remainingBytes = MAX_BYTES - headerSize(config.url, config.user, ctag);
        for (var entry : resources.entrySet()) {
            remainingBytes = admit(remainingBytes, entry.getKey(), entry.getValue());
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(MAX_BYTES - remainingBytes);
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
            }
        }
        return buffer.toByteArray();
    }

    static CalendarCache decode(CalendarConfig config, byte[] bytes) throws IOException {
        if (bytes.length > MAX_BYTES) throw new AgendaException(AgendaException.Reason.SIZE);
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

    String digest() {
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        ByteBuffer length = ByteBuffer.allocate(Integer.BYTES);
        for (Resource resource : resources.values()) {
            byte[] data = resource.data().getBytes(StandardCharsets.UTF_8);
            digest.update(length.putInt(0, data.length).array());
            digest.update(data);
        }
        return Base64.getEncoder().encodeToString(digest.digest());
    }

    static int headerSize(String url, String user, String ctag) {
        long tagSize = ctag == null ? 0 : Utf8.size(ctag);
        return Math.toIntExact(3 * Integer.BYTES + modifiedUtfSize(url) + modifiedUtfSize(user) + tagSize);
    }

    static int admit(int remainingBytes, String path, Resource resource) throws AgendaException {
        long size = 3 * Integer.BYTES + Utf8.size(path) + Utf8.size(resource.etag()) + Utf8.size(resource.data());
        if (size > remainingBytes) throw new AgendaException(AgendaException.Reason.SIZE);
        return remainingBytes - (int) size;
    }

    private static int modifiedUtfSize(String value) {
        int size = Short.BYTES;
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            if (character >= 1 && character <= 0x7f) size++;
            else if (character <= 0x7ff) size += 2;
            else size += 3;
        }
        return size;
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
