package app.tekit.bridge;

import app.tekit.bridge.IEngListener;

/** eng's binder, handed to the App through its ContentProvider. */
interface IEngService {
    /**
     * Runs an App-facing eng method. Returns an encoded protocol frame: "response" or "failure".
     * Blocks until done; call it off the main thread.
     */
    String call(String method, String paramsJson);

    /** Replaces the App's event listener. eng links to its death. */
    void setListener(IEngListener listener);
}
