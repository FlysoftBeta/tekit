package app.tekit.bridge;

import android.os.ParcelFileDescriptor;
import app.tekit.bridge.ISystemdCallback;

/** teksystemd's binder, handed to the App through its ContentProvider. */
interface ISystemdService {
    /**
     * Runs one App-facing teksystemd method. Returns an encoded protocol frame: "response" or
     * "failure". Blocks until done; call it off the main thread. teksystemd keeps it so releases
     * that predate callAsync (the App that polls a newly deployed daemon) keep working.
     */
    String call(String method, String paramsJson);

    /**
     * Opens the system's snapshot of a task into snapshot[0]; a screen is too large for a JSON
     * reply. Returns a frame like call(); a task without a snapshot is NOT_FOUND.
     */
    String openTaskSnapshot(int taskId, out ParcelFileDescriptor[] snapshot);

    /**
     * Runs one App-facing teksystemd method without holding the binder thread: returns at once and
     * delivers the frame call() would return to [callback] when the method finishes. The long
     * methods (install, teardown, reconnecting tekrootd) are called this way.
     */
    oneway void callAsync(String method, String paramsJson, ISystemdCallback callback);

    /**
     * Plans the application list read from [list] (gzip JSON, closed by the callee); a read-only
     * preview. The frame delivered to [callback] has the plan as its result.
     */
    oneway void appListPlan(in ParcelFileDescriptor list, ISystemdCallback callback);

    /**
     * Applies the selected changes (paramsJson) of the application list read from [list], planned
     * against the databases as they are now. The frame goes to [callback].
     */
    oneway void appListApply(in ParcelFileDescriptor list, String paramsJson, ISystemdCallback callback);

    /**
     * Writes one whole file of the open self-update upload (paramsJson: name and size) from [file],
     * closed by the callee. The frame goes to [callback].
     */
    oneway void updateWrite(String paramsJson, in ParcelFileDescriptor file, ISystemdCallback callback);

    /**
     * Opens one file of a log item into file[0] (paramsJson: item id and kind); the caller closes
     * it. Returns a frame like call(); a missing item or file is NOT_FOUND.
     */
    String logOpen(String paramsJson, out ParcelFileDescriptor[] file);
}
