package io.legado.app.ui.book.audio;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsProvider;

import androidx.test.platform.app.InstrumentationRegistry;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** A separate test APK owns each tree, so the app needs a real prefix grant. */
public final class AudioCacheDocumentsProvider extends DocumentsProvider {
    private static final Pattern TREE = Pattern.compile("audio-[rc]-[0-9a-f-]{36}");
    private static final int ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION
            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final String[] COLUMNS = {
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS
    };

    public interface TreeAction {
        void run(Uri tree) throws Exception;
    }

    public static void withTree(boolean renameSupported, TreeAction block) throws Exception {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        String owner = instrumentation.getContext().getPackageName();
        String id = (renameSupported ? "audio-r-" : "audio-c-") + UUID.randomUUID();
        Intent request = new Intent().setClassName(owner, Grants.class.getName())
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES).putExtra("id", id);
        Context app = instrumentation.getTargetContext();
        sendAndWait(app, request.putExtra("grant", true));
        try {
            block.run(treeUri(owner, id));
        } finally {
            sendAndWait(app, request.putExtra("grant", false));
        }
    }

    private static Uri treeUri(String owner, String id) {
        return DocumentsContract.buildTreeDocumentUri(owner + ".audioCache", id);
    }

    private static void sendAndWait(Context app, Intent request) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        BroadcastReceiver result = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (getResultCode() == Activity.RESULT_OK) done.countDown();
            }
        };
        app.sendOrderedBroadcast(request, null, result, null, Activity.RESULT_CANCELED, null, null);
        if (!done.await(10, TimeUnit.SECONDS)) throw new AssertionError("Audio tree grant failed");
    }

    public static final class Grants extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            String id = intent.getStringExtra("id");
            if (id == null || !TREE.matcher(id).matches() || !isOrderedBroadcast()) return;
            String owner = context.getPackageName();
            Uri uri = treeUri(owner, id);
            File root = new File(context.getCacheDir(), id);
            if (intent.getBooleanExtra("grant", false)) {
                if (!root.mkdir()) return;
                context.grantUriPermission(owner.replaceFirst("\\.test$", ""), uri,
                        ACCESS | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
            } else {
                context.revokeUriPermission(uri, ACCESS);
                remove(root);
            }
            setResultCode(Activity.RESULT_OK);
        }

        private static void remove(File file) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) remove(child);
            if (!file.delete() && file.exists()) throw new IllegalStateException(file.getName());
        }
    }

    @Override public boolean onCreate() { return true; }

    @Override public Cursor queryRoots(String[] projection) {
        return new MatrixCursor(projection == null
                ? new String[]{DocumentsContract.Root.COLUMN_ROOT_ID} : projection);
    }

    private static void checkName(String name) {
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.contains("/")
                || name.contains("\\") || name.indexOf('\0') >= 0) throw new SecurityException(name);
    }

    private File file(String id) {
        String[] path = id.split("/", -1);
        if (!TREE.matcher(path[0]).matches()) throw new SecurityException(id);
        for (String part : path) checkName(part);
        return new File(getContext().getCacheDir(), id);
    }

    @Override public boolean isChildDocument(String parent, String id) {
        return id.startsWith(parent + "/") && file(id).exists();
    }

    private void add(MatrixCursor cursor, String id) throws FileNotFoundException {
        File file = file(id);
        if (!file.exists()) throw new FileNotFoundException(id);
        int flags = file.isDirectory() ? Document.FLAG_DIR_SUPPORTS_CREATE
                : Document.FLAG_SUPPORTS_WRITE | Document.FLAG_SUPPORTS_DELETE;
        if (id.startsWith("audio-r-")) flags |= Document.FLAG_SUPPORTS_RENAME;
        cursor.newRow().add(Document.COLUMN_DOCUMENT_ID, id)
                .add(Document.COLUMN_DISPLAY_NAME, file.getName())
                .add(Document.COLUMN_MIME_TYPE, file.isDirectory()
                        ? Document.MIME_TYPE_DIR : "application/octet-stream")
                .add(Document.COLUMN_SIZE, file.length())
                .add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
                .add(Document.COLUMN_FLAGS, flags);
    }

    @Override public Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
        MatrixCursor cursor = new MatrixCursor(projection == null ? COLUMNS : projection);
        add(cursor, id);
        return cursor;
    }

    @Override public Cursor queryChildDocuments(String parent, String[] projection, String order)
            throws FileNotFoundException {
        MatrixCursor cursor = new MatrixCursor(projection == null ? COLUMNS : projection);
        String[] children = file(parent).list();
        if (children == null) throw new FileNotFoundException(parent);
        for (String child : children) add(cursor, parent + "/" + child);
        return cursor;
    }

    @Override public String createDocument(String parent, String mime, String name)
            throws FileNotFoundException {
        checkName(name);
        // Force the positive case to consume the URI returned by renameDocument.
        if (parent.startsWith("audio-r-") && name.endsWith(".mp3")) {
            throw new UnsupportedOperationException("Expected a rename");
        }
        String id = parent + "/" + name;
        File file = file(id);
        try {
            if (Document.MIME_TYPE_DIR.equals(mime) ? file.mkdir() : file.createNewFile()) return id;
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
        throw new FileNotFoundException(id);
    }

    @Override public String renameDocument(String id, String name) throws FileNotFoundException {
        if (!id.startsWith("audio-r-") || !id.contains("/")) throw new UnsupportedOperationException();
        checkName(name);
        String renamed = id.substring(0, id.lastIndexOf('/') + 1) + name;
        if (file(renamed).exists() || !file(id).renameTo(file(renamed))) throw new FileNotFoundException(id);
        return renamed;
    }

    @Override public void deleteDocument(String id) throws FileNotFoundException {
        if (!id.contains("/") || !file(id).delete()) throw new FileNotFoundException(id);
    }

    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        File file = file(id);
        if (!file.isFile()) throw new FileNotFoundException(id);
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode));
    }
}
