package app.tekit.bridge;

/** The App's receiver of one asynchronous tekit-daemon call's reply. */
interface IDaemonCallback {
    /** The encoded protocol frame ("response" or "failure") of the call; delivered at most once. */
    oneway void onFrame(String frame);
}
