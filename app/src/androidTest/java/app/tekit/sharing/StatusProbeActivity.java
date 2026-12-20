package app.tekit.sharing;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.UriPermission;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;

/** Runs in the test APK process and reports its Android URI permissions and query result. */
public final class StatusProbeActivity extends Activity {
    public static final String TAKE_READ = "takeRead";
    public static final String UID = "uid";
    public static final String URI = "uri";
    public static final String FLAGS = "flags";
    public static final String READ_GRANT = "readGrant";
    public static final String WRITE_GRANT = "writeGrant";
    public static final String PERSISTED_READ = "persistedRead";
    public static final String COLUMNS = "columns";
    public static final String ROW_COUNT = "rowCount";
    public static final String TYPES = "types";
    public static final String VALUES = "values";
    public static final String QUERY_DENIED = "queryDenied";
    public static final String FAILURE = "failure";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Bundle result = new Bundle();
        try {
            Intent request = getIntent();
            Uri uri = request.getData();
            if (uri == null || !"content".equals(uri.getScheme()) || !isStatusAuthority(uri.getAuthority())) {
                throw new IllegalArgumentException("Expected a status preferences URI");
            }
            read(request, uri, result);
        } catch (RuntimeException failure) {
            result.putString(FAILURE, failure.toString());
        } finally {
            setResult(RESULT_OK, new Intent().putExtras(result));
            finish();
        }
    }

    private static boolean isStatusAuthority(String authority) {
        return "app.tekit.status-sharing".equals(authority) || "app.tekit.status-sharing-fixture".equals(authority);
    }

    private void read(Intent request, Uri uri, Bundle result) {
        ContentResolver resolver = getContentResolver();
        result.putInt(UID, Process.myUid());
        result.putString(URI, uri.toString());
        result.putInt(FLAGS, request.getFlags());
        result.putBoolean(READ_GRANT, hasPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION));
        result.putBoolean(WRITE_GRANT, hasPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
        if (request.getBooleanExtra(TAKE_READ, false)) {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        result.putBoolean(PERSISTED_READ, hasPersistedRead(resolver, uri));
        try (Cursor cursor = resolver.query(uri, null, null, null, null)) {
            if (cursor == null) {
                throw new IllegalStateException("Status query returned no cursor");
            }
            result.putStringArray(COLUMNS, cursor.getColumnNames());
            result.putInt(ROW_COUNT, cursor.getCount());
            if (cursor.moveToFirst()) {
                int columnCount = cursor.getColumnCount();
                int[] types = new int[columnCount];
                long[] values = new long[columnCount];
                for (int column = 0; column < columnCount; column++) {
                    types[column] = cursor.getType(column);
                    values[column] = cursor.getLong(column);
                }
                result.putIntArray(TYPES, types);
                result.putLongArray(VALUES, values);
            }
        } catch (SecurityException denied) {
            String message = denied.getMessage();
            result.putString(QUERY_DENIED, message == null ? "" : message);
        }
    }

    private boolean hasPermission(Uri uri, int mode) {
        return checkUriPermission(uri, Process.myPid(), Process.myUid(), mode) == PackageManager.PERMISSION_GRANTED;
    }

    private static boolean hasPersistedRead(ContentResolver resolver, Uri uri) {
        for (UriPermission permission : resolver.getPersistedUriPermissions()) {
            if (uri.equals(permission.getUri()) && permission.isReadPermission() && !permission.isWritePermission()) {
                return true;
            }
        }
        return false;
    }
}
