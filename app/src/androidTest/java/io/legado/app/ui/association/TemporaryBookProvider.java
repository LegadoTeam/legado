package io.legado.app.ui.association;

import android.content.BroadcastReceiver;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Runs in the test APK's own UID. The target app cannot read this fixture without a grant. */
public final class TemporaryBookProvider extends ContentProvider {
    public static Uri bookUri(String testPackage, String id) {
        return new Uri.Builder().scheme("content").authority(testPackage + ".temporaryBook").appendPath(id).build();
    }

    public static final class Grants extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            String id = intent.getStringExtra("id");
            if (id == null) return;
            Uri uri = bookUri(context.getPackageName(), id);
            if (intent.getBooleanExtra("grant", false)) {
                String target = context.getPackageName().replaceFirst("\\.test$", "");
                context.grantUriPermission(target, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else {
                context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
        }
    }

    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) { return "text/plain"; }

    private byte[] contents(Uri uri) {
        return ("TEMPORARY_BOOK " + uri.getLastPathSegment() + "\n").getBytes(StandardCharsets.UTF_8);
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        if (projection == null) projection = new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(projection);
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String column : projection) {
            if (OpenableColumns.DISPLAY_NAME.equals(column)) row.add("Story-" + uri.getLastPathSegment() + ".log");
            else if (OpenableColumns.SIZE.equals(column)) row.add(contents(uri).length);
            else row.add(null);
        }
        return cursor;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException();
        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            try (ParcelFileDescriptor.AutoCloseOutputStream writer = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                writer.write(contents(uri));
            }
            return pipe[0];
        } catch (IOException error) {
            throw new FileNotFoundException(error.toString());
        }
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
