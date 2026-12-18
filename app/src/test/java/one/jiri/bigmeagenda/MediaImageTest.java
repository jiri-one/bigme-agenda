package one.jiri.bigmeagenda;

import static org.junit.Assert.*;
import android.content.ContentProvider;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowContentResolver;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public class MediaImageTest {
    private Context context;
    private SharedPreferences output;
    private ImageProvider provider;
    private MediaImage image;
    @Before public void setup() throws Exception {
        context = RuntimeEnvironment.getApplication();
        output = context.getSharedPreferences("output", Context.MODE_PRIVATE);
        provider = new ImageProvider(context.getCacheDir(), context.getPackageName());
        android.content.pm.ProviderInfo info = new android.content.pm.ProviderInfo();
        info.authority = "media";
        provider.attachInfo(context, info);
        ShadowContentResolver.registerProviderInternal("media", provider);
        image = new MediaImage(context);
    }
    @Test public void rewritesSameRowAndNeverTouchesUnchangedOutput() throws Exception {
        assertTrue(image.publish(new byte[]{1,2,3}, false));
        assertEquals(1, provider.inserts); assertEquals(0, provider.row(1).pending);
        int writes = provider.writes, updates = provider.updates;
        assertFalse(image.publish(new byte[]{1,2,3}, false));
        assertEquals(writes, provider.writes); assertEquals(updates, provider.updates);
        assertTrue(new MediaImage(context).publish(new byte[]{4,5}, false));
        assertEquals(1, provider.inserts); assertArrayEquals(new byte[]{4,5}, provider.row(1).bytes());
        assertEquals("Pictures/BigmeAgenda/", provider.inserted.getAsString(MediaStore.Images.Media.RELATIVE_PATH));
        assertEquals("agenda.png", provider.inserted.getAsString(MediaStore.Images.Media.DISPLAY_NAME));
    }
    @Test public void failedWriteRestoresLastGoodBytesAndVisibility() throws Exception {
        image.publish(new byte[]{1,2,3}, false);
        provider.failNextWrite = true;
        assertThrows(IOException.class, () -> image.publish(new byte[]{4,5}, false));
        assertArrayEquals(new byte[]{1,2,3}, provider.row(1).bytes());
        assertEquals(0, provider.row(1).pending); assertEquals(1, provider.inserts);
        assertTrue(image.publish(new byte[]{4,5}, false));
    }
    @Test public void recoversProcessDeathDuringExistingFileRewrite() throws Exception {
        image.publish(new byte[]{1,2,3}, false);
        Files.write(provider.row(1).file.toPath(), new byte[]{99});
        provider.row(1).setPending(1);
        output.edit().putBoolean("dirty", true).commit();
        new MediaImage(context).publish(new byte[]{1,2,3}, false);
        assertEquals(0, provider.row(1).pending); assertEquals(1, provider.inserts);
        assertArrayEquals(new byte[]{1,2,3}, provider.row(1).bytes());
    }
    @Test public void processDeathBeforeFirstPublishCannotLeaveMatchingBytesPending() throws Exception {
        image.publish(new byte[]{1,2,3}, false);
        assertTrue(new File(context.getNoBackupFilesDir(), "agenda-last.png").delete());
        provider.row(1).setPending(1);
        output.edit().putBoolean("dirty", true).commit();
        assertTrue(new MediaImage(context).publish(new byte[]{1,2,3}, false));
        assertEquals(0, provider.row(1).pending); assertEquals(1, provider.inserts);
    }
    @Test public void retriesFirstFailedWriteWithoutCreatingAnotherRow() throws Exception {
        provider.failNextWrite = true;
        assertThrows(IOException.class, () -> image.publish(new byte[]{7}, false));
        assertEquals(1, provider.row(1).pending);
        assertTrue(image.publish(new byte[]{7}, false));
        assertEquals(1, provider.inserts); assertEquals(0, provider.row(1).pending);
    }
    @Test public void stoppingBeforeRewriteKeepsPreviouslySelectedPathVisible() throws Exception {
        image.publish(new byte[]{1,2,3}, false);
        provider.crashNextWrite = true;
        assertThrows(ProcessStopped.class, () -> image.publish(new byte[]{4,5}, false));
        assertEquals(0, provider.row(1).pending);
        assertTrue(provider.row(1).file.isFile());
        assertArrayEquals(new byte[]{1,2,3}, provider.row(1).bytes());
        assertTrue(output.getBoolean("dirty", false));
        new MediaImage(context).publish(new byte[]{4,5}, false);
        assertArrayEquals(new byte[]{4,5}, provider.row(1).bytes());
        assertEquals(1, provider.inserts);
    }
    @Test public void recoversPendingRowEvenWhenDirtyPreferenceWasNotSaved() throws Exception {
        image.publish(new byte[]{1,2,3}, false);
        provider.row(1).setPending(1);
        assertFalse(provider.row(1).file.exists());
        assertFalse(output.getBoolean("dirty", false));
        new MediaImage(context).publish(new byte[]{1,2,3}, false);
        assertEquals(0, provider.row(1).pending);
        assertArrayEquals(new byte[]{1,2,3}, provider.row(1).bytes());
        assertEquals(1, provider.inserts);
    }
    @Test public void retainsProviderRenamedImageAfterNameCollision() throws Exception {
        provider.assignedName = "agenda (1).png";
        assertTrue(image.publish(new byte[]{1,2,3}, false));
        assertTrue(new MediaImage(context).publish(new byte[]{4,5}, false));
        assertEquals(1, provider.inserts);
        assertEquals("Pictures/BigmeAgenda/agenda (1).png", MediaImage.outputPath(context));
        assertArrayEquals(new byte[]{4,5}, provider.row(1).bytes());
    }
    @Test public void recoversRenamedOwnedRowAfterLosingSavedUri() throws Exception {
        provider.assignedName = "agenda (1).png";
        image.publish(new byte[]{1,2,3}, false);
        output.edit().clear().commit();
        assertTrue(new MediaImage(context).publish(new byte[]{4,5}, false));
        assertEquals(1, provider.inserts);
        assertEquals("Pictures/BigmeAgenda/agenda (1).png", MediaImage.outputPath(context));
    }
    @Test public void backgroundRunWaitsForImageHiddenDuringMediaRescan() throws Exception {
        image.publish(new byte[]{1,2,3}, false);
        provider.row(1).hidden = true;
        assertThrows(IOException.class, () -> new MediaImage(context).publish(new byte[]{4,5}, false));
        assertEquals(1, provider.inserts);
        provider.row(1).hidden = false;
        assertTrue(new MediaImage(context).publish(new byte[]{4,5}, false));
        assertEquals(1, provider.inserts);
        assertArrayEquals(new byte[]{4,5}, provider.row(1).bytes());
        assertFalse(output.contains("missing"));
    }
    @Test public void unavailableMediaStoreNeverCountsAsMissingImage() throws Exception {
        provider.unavailable = true;
        assertThrows(IOException.class, () -> image.publish(new byte[]{1,2,3}, true));
        assertEquals(0, provider.inserts);
        provider.unavailable = false;
        image.publish(new byte[]{1,2,3}, true);
        provider.unavailable = true;
        assertThrows(IOException.class, () -> new MediaImage(context).publish(new byte[]{4,5}, true));
        assertThrows(IOException.class, () -> new MediaImage(context).publish(new byte[]{4,5}, false));
        assertEquals(1, provider.inserts);
        assertFalse(output.contains("missing"));
    }
    @Test public void evenTheOpenAppWaitsWhileMediaStoreRebuildsTheImageRow() throws Exception {
        image.publish(new byte[]{1,2,3}, false);
        provider.row(1).indexing = true;
        assertThrows(IOException.class, () -> new MediaImage(context).publish(new byte[]{4,5}, true));
        assertThrows(IOException.class, () -> new MediaImage(context).publish(new byte[]{4,5}, false));
        assertEquals(1, provider.inserts);
        assertArrayEquals(new byte[]{1,2,3}, provider.row(1).bytes());
        provider.row(1).indexing = false;
        assertTrue(new MediaImage(context).publish(new byte[]{4,5}, false));
        assertEquals(1, provider.inserts);
        assertArrayEquals(new byte[]{4,5}, provider.row(1).bytes());
    }
    @Test public void trashedImageCountsAsMissing() throws Exception {
        image.publish(new byte[]{1,2,3}, false);
        provider.row(1).trashed = true;
        assertThrows(IOException.class, () -> new MediaImage(context).publish(new byte[]{4,5}, false));
        assertTrue(new MediaImage(context).publish(new byte[]{4,5}, true));
        assertEquals(2, provider.inserts);
        assertArrayEquals(new byte[]{1,2,3}, provider.row(1).bytes());
        assertArrayEquals(new byte[]{4,5}, provider.row(2).bytes());
    }
    @Test public void keepsEveryOwnedCopyCurrentAfterAnEarlierFork() throws Exception {
        image.publish(new byte[]{1,2,3}, false);
        provider.row(1).hidden = true;
        provider.assignedName = "agenda (1).png";
        assertTrue(new MediaImage(context).publish(new byte[]{4,5}, true));
        assertEquals(2, provider.inserts);
        assertEquals("Pictures/BigmeAgenda/agenda (1).png", MediaImage.outputPath(context));
        provider.row(1).hidden = false;
        int writes = provider.writes;
        assertTrue(new MediaImage(context).publish(new byte[]{4,5}, false));
        assertEquals(writes + 1, provider.writes);
        assertArrayEquals(new byte[]{4,5}, provider.row(1).bytes());
        assertEquals("Pictures/BigmeAgenda/agenda.png", MediaImage.outputPath(context));
        assertTrue(new MediaImage(context).publish(new byte[]{6}, false));
        assertArrayEquals(new byte[]{6}, provider.row(1).bytes());
        assertArrayEquals(new byte[]{6}, provider.row(2).bytes());
        assertEquals(2, provider.inserts);
    }
    @Test public void failingCopyNeitherBlocksNorRollsBackTheOthers() throws Exception {
        image.publish(new byte[]{1,2,3}, false);
        provider.add("agenda (1).png", context.getPackageName());
        image.publish(new byte[]{1,2,3}, false);
        provider.row(1).failNextWrite = true;
        assertThrows(IOException.class, () -> new MediaImage(context).publish(new byte[]{4,5}, false));
        assertArrayEquals(new byte[]{1,2,3}, provider.row(1).bytes());
        assertArrayEquals(new byte[]{4,5}, provider.row(2).bytes());
        assertFalse(output.getBoolean("dirty", true));
        int writes = provider.writes;
        assertTrue(new MediaImage(context).publish(new byte[]{4,5}, false));
        assertEquals(writes + 1, provider.writes);
        assertArrayEquals(new byte[]{4,5}, provider.row(1).bytes());
    }
    @Test public void persistentlyFailingCopyNeverFreezesTheOthers() throws Exception {
        image.publish(new byte[]{1,2,3}, false);
        provider.add("agenda (1).png", context.getPackageName()).broken = true;
        assertThrows(IOException.class, () -> new MediaImage(context).publish(new byte[]{4,5}, false));
        assertArrayEquals(new byte[]{4,5}, provider.row(1).bytes());
        assertThrows(IOException.class, () -> new MediaImage(context).publish(new byte[]{6}, false));
        assertArrayEquals(new byte[]{6}, provider.row(1).bytes());
        assertEquals(1, provider.inserts);
        assertTrue(output.getBoolean("dirty", false));
    }
    @Test public void restoresEveryCopyAfterProcessDeathDuringRewrite() throws Exception {
        image.publish(new byte[]{1,2,3}, false);
        provider.add("agenda (1).png", context.getPackageName());
        image.publish(new byte[]{4,5}, false);
        Files.write(provider.row(1).file.toPath(), new byte[]{99});
        Files.write(provider.row(2).file.toPath(), new byte[]{98});
        output.edit().putBoolean("dirty", true).commit();
        assertFalse(new MediaImage(context).publish(new byte[]{4,5}, false));
        assertArrayEquals(new byte[]{4,5}, provider.row(1).bytes());
        assertArrayEquals(new byte[]{4,5}, provider.row(2).bytes());
        assertFalse(output.getBoolean("dirty", true));
    }
    @Test public void ignoresImagesOwnedByOtherApps() throws Exception {
        provider.add("agenda.png", "other.app");
        assertTrue(image.publish(new byte[]{1,2,3}, false));
        assertEquals(1, provider.inserts);
        assertArrayEquals(new byte[0], provider.row(1).bytes());
        assertArrayEquals(new byte[]{1,2,3}, provider.row(2).bytes());
    }
    @Test public void openAppRecreatesDeletedImageAtOnce() throws Exception {
        image.publish(new byte[]{1,2,3}, false);
        provider.rows.remove(1L);
        assertThrows(IOException.class, () -> new MediaImage(context).publish(new byte[]{4,5}, false));
        assertEquals(1, provider.inserts);
        assertTrue(new MediaImage(context).publish(new byte[]{4,5}, true));
        assertEquals(2, provider.inserts);
        assertArrayEquals(new byte[]{4,5}, provider.row(2).bytes());
        assertFalse(output.contains("missing"));
    }
    @Test public void backgroundRecreatesImageOnlyAfterAnHourOfCheckedAbsence() throws Exception {
        image.publish(new byte[]{1,2,3}, false);
        provider.rows.remove(1L);
        assertThrows(IOException.class, () -> new MediaImage(context).publish(new byte[]{4,5}, false));
        assertThrows(IOException.class, () -> new MediaImage(context).publish(new byte[]{4,5}, false));
        long now = System.currentTimeMillis();
        for (long[] times : new long[][]{{now - TimeUnit.MINUTES.toMillis(61), now - TimeUnit.MINUTES.toMillis(61)},
                {now - TimeUnit.HOURS.toMillis(3), now - TimeUnit.MINUTES.toMillis(61)}, {now + TimeUnit.DAYS.toMillis(1), now}}) {
            output.edit().putLong("missing", times[0]).putLong("missing_checked", times[1]).commit();
            assertThrows(IOException.class, () -> new MediaImage(context).publish(new byte[]{4,5}, false));
            assertEquals(1, provider.inserts);
        }
        output.edit().putLong("missing", now - TimeUnit.MINUTES.toMillis(61)).putLong("missing_checked", now - TimeUnit.MINUTES.toMillis(30)).commit();
        assertTrue(new MediaImage(context).publish(new byte[]{4,5}, false));
        assertEquals(2, provider.inserts);
        assertFalse(output.contains("missing"));
        assertFalse(output.contains("missing_checked"));
    }
    private static final class ImageProvider extends ContentProvider {
        final File directory;
        final String owner;
        final TreeMap<Long, Row> rows = new TreeMap<>();
        ContentValues inserted;
        int inserts, writes, updates;
        long nextId = 1;
        boolean failNextWrite, crashNextWrite, unavailable;
        String assignedName = "agenda.png";
        ImageProvider(File directory, String owner) { this.directory = directory; this.owner = owner; }
        Row row(long id) { return rows.get(id); }
        Row add(String name, String rowOwner) throws IOException {
            Row row = new Row(nextId++, name, rowOwner);
            Files.write(row.file.toPath(), new byte[0]);
            rows.put(row.id, row);
            return row;
        }
        @Override public boolean onCreate() { return true; }
        @Override public String getType(Uri uri) { return "image/png"; }
        @Override public Uri insert(Uri uri, ContentValues values) {
            inserts++; inserted = new ContentValues(values);
            Row row;
            try { row = add(assignedName, owner); } catch (IOException e) { throw new IllegalStateException(e); }
            row.setPending(1);
            return ContentUris.withAppendedId(uri, row.id);
        }
        @Override public Cursor query(Uri uri, String[] columns, String selection, String[] args, String sort) {
            if (unavailable) return null;
            MatrixCursor cursor = new MatrixCursor(columns);
            Long id = item(uri);
            for (Row row : rows.values()) {
                // Like MediaProvider, only a lookup by ID returns pending and trashed rows.
                if (row.hidden || (id == null ? row.pending == 1 || row.trashed : row.id != id)) continue;
                Object[] values = new Object[columns.length];
                for (int i = 0; i < columns.length; i++) values[i] = row.column(columns[i]);
                cursor.addRow(values);
            }
            return cursor;
        }
        @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
            updates++;
            Row row = visible(uri);
            if (row == null) return 0;
            if (values.containsKey(MediaStore.Images.Media.IS_PENDING)) row.setPending(values.getAsInteger(MediaStore.Images.Media.IS_PENDING));
            return 1;
        }
        @Override public int delete(Uri uri, String selection, String[] args) { throw new AssertionError("Must retain row"); }
        @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            Row row = visible(uri);
            if (row == null || row.broken) throw new FileNotFoundException(uri.toString());
            if (mode.contains("w")) {
                writes++;
                if (crashNextWrite) { crashNextWrite = false; throw new ProcessStopped(); }
                if (failNextWrite || row.failNextWrite) {
                    failNextWrite = row.failNextWrite = false;
                    throw new FileNotFoundException("Synthetic failure");
                }
            }
            return ParcelFileDescriptor.open(row.current(),
                    mode.contains("w") ? ParcelFileDescriptor.MODE_READ_WRITE : ParcelFileDescriptor.MODE_READ_ONLY);
        }
        private Row visible(Uri uri) {
            Long id = item(uri);
            Row row = id == null ? null : rows.get(id);
            return row == null || row.hidden ? null : row;
        }
        private static Long item(Uri uri) {
            return uri.getPathSegments().size() > 3 ? ContentUris.parseId(uri) : null;
        }
        final class Row {
            final long id;
            final String name, rowOwner;
            final File file, pendingFile;
            int pending;
            boolean hidden, indexing, trashed, broken, failNextWrite;
            Row(long id, String name, String rowOwner) {
                this.id = id; this.name = name; this.rowOwner = rowOwner;
                file = new File(directory, id + ".png");
                pendingFile = new File(directory, ".pending-" + id + ".png");
            }
            File current() { return pending == 1 ? pendingFile : file; }
            byte[] bytes() throws IOException { return Files.readAllBytes(current().toPath()); }
            Object column(String column) {
                switch (column) {
                    case MediaStore.Images.Media._ID: return id;
                    case MediaStore.Images.Media.OWNER_PACKAGE_NAME: return rowOwner;
                    // A row restored after a MediaStore rebuild has its owner before the scanner fills in the rest.
                    case MediaStore.Images.Media.RELATIVE_PATH: return indexing ? null : "Pictures/BigmeAgenda/";
                    case MediaStore.Images.Media.DISPLAY_NAME: return indexing ? null : name;
                    case MediaStore.Images.Media.MIME_TYPE: return indexing ? null : "image/png";
                    case MediaStore.Images.Media.IS_PENDING: return pending;
                    case MediaStore.MediaColumns.IS_TRASHED: return trashed ? 1 : 0;
                    default: throw new AssertionError(column);
                }
            }
            void setPending(int value) {
                if (pending == value) return;
                try { Files.move(current().toPath(), (value == 1 ? pendingFile : file).toPath(), StandardCopyOption.REPLACE_EXISTING); }
                catch (IOException e) { throw new IllegalStateException(e); }
                pending = value;
            }
        }
    }
    private static final class ProcessStopped extends Error {}
}
