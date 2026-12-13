package app.tekit.bridge;

import android.os.ParcelFileDescriptor;
import app.tekit.bridge.IDaemonCallback;

/** tekit-daemon's binder, handed to the App through its ContentProvider. */
interface IDaemonService {
    /** Runs one App-facing tekit-daemon method; the frame goes to [callback]. */
    oneway void call(String method, String paramsJson, IDaemonCallback callback);

    /** Like [call]; [file] is owned by the method direction (install reads it, log snapshot writes it). */
    oneway void callWithFile(String method, String paramsJson, in ParcelFileDescriptor file,
            IDaemonCallback callback);

    /** Like [call]; [files] carry a base APK followed by its splits. */
    oneway void callWithFiles(String method, String paramsJson, in ParcelFileDescriptor[] files,
            IDaemonCallback callback);
}
