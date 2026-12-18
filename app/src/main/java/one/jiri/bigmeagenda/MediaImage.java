package one.jiri.bigmeagenda;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public final class MediaImage {
    private static final String PATH = "Pictures/BigmeAgenda/", NAME = "agenda.png";
    private static final Pattern OWNED_NAME = Pattern.compile("agenda(?: \\(\\d+\\))?\\.png");
    private static final String[] COLUMNS = columns();
    private static final long MISSING_GRACE = TimeUnit.HOURS.toMillis(1);
    private final Context context;
    private final ContentResolver resolver;
    private final SharedPreferences prefs;
    private final AtomicFile lastGood;
    public MediaImage(Context context) {
        this.context = context;
        resolver = context.getContentResolver();
        prefs = context.getSharedPreferences("output", Context.MODE_PRIVATE);
        lastGood = new AtomicFile(new File(context.getNoBackupFilesDir(), "agenda-last.png"));
    }
    public static String outputPath(Context context) {
        return context.getSharedPreferences("output", Context.MODE_PRIVATE).getString("path", PATH + NAME);
    }
    public boolean publish(byte[] png, boolean interactive) throws IOException {
        // Bigme may show any copy left by an earlier insert, so every owned copy stays current.
        List<Uri> images = find();
        for (Uri uri : images) {
            if (isPending(uri)) { save(prefs.edit().putBoolean("dirty", true)); break; }
        }
        boolean recovering = prefs.getBoolean("dirty", false), marked = recovering, changed = false, intact = true;
        if (images.isEmpty()) images = Collections.singletonList(create(interactive));
        byte[] good = lastGood.getBaseFile().exists() ? lastGood.readFully() : null;
        byte[] digest = hash(png);
        Exception failure = null;
        // One failing copy must neither block nor roll back the copy that Bigme shows.
        for (Uri uri : images) {
            try {
                if (recovering && good != null) { write(uri, good); finish(uri); }
                // Another app may have changed a file since our last write.
                if ((!recovering || good != null) && current(uri, digest)) continue;
                if (!marked) { save(prefs.edit().putBoolean("dirty", true)); marked = true; }
                // Pending updates hide the selected path if this process is killed.
                write(uri, png);
                if (!Arrays.equals(digest, currentHash(uri))) throw new IOException("media verify");
                finish(uri);
                changed = true;
            } catch (IOException | RuntimeException e) {
                if (failure == null) failure = e;
                intact &= good != null && restored(uri, good);
            }
        }
        if (changed) {
            FileOutputStream backup = lastGood.startWrite();
            try { backup.write(png); lastGood.finishWrite(backup); }
            catch (IOException e) { lastGood.failWrite(backup); throw e; }
        }
        if (marked && intact) save(prefs.edit().putBoolean("dirty", false));
        if (failure instanceof IOException) throw (IOException) failure;
        if (failure != null) throw (RuntimeException) failure;
        return changed;
    }
    private List<Uri> find() throws IOException {
        TreeMap<Long, String> owned = new TreeMap<>();
        String saved = prefs.getString("uri", null);
        if (saved != null) {
            Uri uri = Uri.parse(saved);
            String name = ownedName(uri);
            if (name != null) owned.put(ContentUris.parseId(uri), name);
        }
        try (Cursor cursor = query(collection(), MediaStore.Images.Media.RELATIVE_PATH + "=? AND "
                + MediaStore.Images.Media.MIME_TYPE + "=? AND " + MediaStore.Images.Media.OWNER_PACKAGE_NAME + "=?",
                new String[]{PATH, "image/png", context.getPackageName()})) {
            while (cursor.moveToNext()) {
                String name = ownedName(cursor);
                if (name != null) owned.put(cursor.getLong(0), name);
            }
        }
        List<Uri> images = new ArrayList<>();
        for (long id : owned.keySet()) images.add(ContentUris.withAppendedId(collection(), id));
        if (!owned.isEmpty()) remember(images.get(0), owned.firstEntry().getValue());
        return images;
    }
    private Uri create(boolean interactive) throws IOException {
        String saved = prefs.getString("uri", null);
        // After a restart MediaProvider can hide the image for a while, and a new file would leave Bigme on the old one.
        if (saved != null && (!interactive || indexing(Uri.parse(saved))) && !missingTooLong()) {
            throw new IOException("media missing");
        }
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, NAME);
        values.put(MediaStore.Images.Media.RELATIVE_PATH, PATH);
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
        values.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri uri = resolver.insert(collection(), values);
        if (uri == null) throw new IOException("media insert");
        String name = ownedName(uri);
        if (name == null) throw new IOException("media ownership");
        remember(uri, name);
        return uri;
    }
    // A recovered MediaStore row gets its owner back before the scanner fills in its folder and name.
    private boolean indexing(Uri uri) throws IOException {
        try (Cursor c = query(uri, null, null)) {
            return c.moveToFirst() && context.getPackageName().equals(c.getString(1))
                    && (c.isNull(2) || c.isNull(3) || c.isNull(4));
        }
    }
    private boolean missingTooLong() throws IOException {
        long now = System.currentTimeMillis(), since = prefs.getLong("missing", 0), checked = prefs.getLong("missing_checked", 0);
        // Checks hours apart, as in Doze or with the phone off, cannot tell a deleted image from a later rescan.
        boolean continuous = since > 0 && since <= checked && checked <= now && now - checked < MISSING_GRACE;
        save(prefs.edit().putLong("missing", continuous ? since : now).putLong("missing_checked", now));
        return continuous && now - since >= MISSING_GRACE;
    }
    private String ownedName(Uri uri) throws IOException {
        try (Cursor cursor = query(uri, null, null)) { return cursor.moveToFirst() ? ownedName(cursor) : null; }
    }
    private String ownedName(Cursor c) {
        if (!context.getPackageName().equals(c.getString(1)) || !PATH.equals(c.getString(2))
                || !"image/png".equals(c.getString(4)) || c.getColumnCount() > 5 && c.getInt(5) != 0) return null;
        String name = c.getString(3);
        return name != null && OWNED_NAME.matcher(name).matches() ? name : null;
    }
    private Cursor query(Uri uri, String selection, String[] args) throws IOException {
        Cursor cursor = resolver.query(uri, COLUMNS, selection, args, MediaStore.Images.Media._ID + " ASC");
        // Null means MediaProvider is unavailable, not that the image is gone.
        if (cursor == null) throw new IOException("media query");
        return cursor;
    }
    private void remember(Uri uri, String name) throws IOException {
        String path = PATH + name;
        if (!uri.toString().equals(prefs.getString("uri", null)) || !path.equals(prefs.getString("path", null))
                || prefs.contains("missing")) {
            save(prefs.edit().putString("uri", uri.toString()).putString("path", path).remove("missing").remove("missing_checked"));
        }
    }
    private static Uri collection() { return MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY); }
    // Lookups by ID also return trashed rows, whose files Bigme can no longer open.
    private static String[] columns() {
        String[] columns = {MediaStore.Images.Media._ID, MediaStore.Images.Media.OWNER_PACKAGE_NAME,
                MediaStore.Images.Media.RELATIVE_PATH, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.MIME_TYPE};
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return columns;
        String[] trash = Arrays.copyOf(columns, columns.length + 1);
        trash[columns.length] = MediaStore.MediaColumns.IS_TRASHED;
        return trash;
    }
    private boolean isPending(Uri uri) throws IOException {
        try (Cursor c = resolver.query(uri, new String[]{MediaStore.Images.Media.IS_PENDING}, null, null, null)) {
            if (c == null || !c.moveToFirst()) throw new IOException("media state");
            return c.getInt(0) != 0;
        }
    }
    private boolean restored(Uri uri, byte[] good) {
        try { write(uri, good); finish(uri); return true; }
        catch (IOException | RuntimeException e) { return false; }
    }
    private boolean current(Uri uri, byte[] digest) {
        try { return Arrays.equals(digest, currentHash(uri)); }
        catch (IOException | RuntimeException e) { return false; }
    }
    private byte[] currentHash(Uri uri) throws IOException {
        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null) return new byte[0];
            return hash(CalDavClient.readBounded(in));
        }
    }
    private void write(Uri uri, byte[] bytes) throws IOException {
        ParcelFileDescriptor descriptor = resolver.openFileDescriptor(uri, "rw");
        if (descriptor == null) throw new IOException("media open");
        try (ParcelFileDescriptor.AutoCloseOutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(descriptor)) {
            FileChannel channel = out.getChannel();
            channel.position(0);
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.truncate(bytes.length);
            channel.force(true);
        }
    }
    private void finish(Uri uri) throws IOException {
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.IS_PENDING, 0);
        values.put(MediaStore.Images.Media.DATE_MODIFIED, System.currentTimeMillis() / 1000);
        if (resolver.update(uri, values, null, null) != 1) throw new IOException("media finish");
    }
    private static byte[] hash(byte[] bytes) {
        try { return MessageDigest.getInstance("SHA-256").digest(bytes); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static void save(SharedPreferences.Editor edit) throws IOException {
        if (!edit.commit()) throw new IOException("media state");
    }
}
