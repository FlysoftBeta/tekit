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
}
