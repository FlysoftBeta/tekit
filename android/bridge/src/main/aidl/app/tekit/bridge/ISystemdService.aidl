package app.tekit.bridge;

import android.os.ParcelFileDescriptor;

/** teksystemd's binder, handed to the App through its ContentProvider. */
interface ISystemdService {
    /**
     * Runs one App-facing teksystemd method. Returns an encoded protocol frame: "response" or
     * "failure". Blocks until done; call it off the main thread.
     */
    String call(String method, String paramsJson);

    /**
     * Opens the system's snapshot of a task into snapshot[0]; a screen is too large for a JSON
     * reply. Returns a frame like call(); a task without a snapshot is NOT_FOUND.
     */
    String openTaskSnapshot(int taskId, out ParcelFileDescriptor[] snapshot);

    /**
     * Plans the application list read from [list] (gzip JSON, closed by the callee); a read-only
     * preview. Returns a frame like call() whose result is the plan.
     */
    String appListPlan(in ParcelFileDescriptor list);

    /**
     * Applies the selected changes (paramsJson) of the application list read from [list], planned
     * against the databases as they are now. Returns a frame like call().
     */
    String appListApply(in ParcelFileDescriptor list, String paramsJson);
}
