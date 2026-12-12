package app.tekit.bridge;

import android.os.ParcelFileDescriptor;
import app.tekit.bridge.IDaemonCallback;

interface IDaemonService {
    String call(String method, String paramsJson);
    void callAsync(String method, String paramsJson, IDaemonCallback callback);
    oneway void installApk(in ParcelFileDescriptor apk, String metadataJson, IDaemonCallback callback);
}
