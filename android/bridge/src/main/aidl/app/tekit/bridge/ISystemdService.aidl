package app.tekit.bridge;

/** teksystemd's binder, handed to the App through its ContentProvider. */
interface ISystemdService {
    /**
     * Runs one App-facing teksystemd method. Returns an encoded protocol frame: "response" or
     * "failure". Blocks until done; call it off the main thread.
     */
    String call(String method, String paramsJson);
}
