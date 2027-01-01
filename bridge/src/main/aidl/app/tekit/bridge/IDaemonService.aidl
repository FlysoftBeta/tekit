package app.tekit.bridge;

import android.os.ParcelFileDescriptor;
import android.os.IBinder;
import android.view.MotionEvent;
import android.view.Surface;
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

    /**
     * Opens the system's persisted snapshot of a task into snapshot[0]; the caller closes it.
     * Returns an encoded protocol frame like call(); a task without a snapshot is NOT_FOUND.
     * The caller must pass a one-element array.
     */
    String openTaskSnapshot(int taskId, out ParcelFileDescriptor[] snapshot);

    /** Streams logcat until the sink's reader closes; the stream owns and closes [sink]. */
    oneway void startLogStream(in ParcelFileDescriptor sink, IDaemonCallback callback);

    /**
     * Copies one `dmesg -r` snapshot into [sink], closes it, and reports the end through [callback].
     */
    oneway void startDmesgStream(in ParcelFileDescriptor sink, IDaemonCallback callback);

    /** Copies the whole logcat buffer into [sink], closes it, and reports the end through [callback]. */
    oneway void startLogcatDump(in ParcelFileDescriptor sink, IDaemonCallback callback);

    oneway void closeLiveFloat(IBinder owner, IDaemonCallback callback);

    oneway void forwardLiveFloatTouch(IBinder owner, in MotionEvent event);

    oneway void openFloatingDisplay(String paramsJson, in Surface surface, IBinder owner, IDaemonCallback callback);

    oneway void configureFloatingDisplay(IBinder owner, in @nullable Surface surface,
            int width, int height, int densityDpi, IDaemonCallback callback);

    oneway void dismissFloatingDisplay(IBinder owner, IDaemonCallback callback);
    oneway void updateFloatingTapRegion(IBinder owner, IBinder windowSession, IBinder window,
            int left, int top, int width, int height);
    oneway void returnFloatingDisplayToBackground(IBinder owner, IDaemonCallback callback);
}
