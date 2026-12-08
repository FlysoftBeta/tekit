package app.tekit.bridge;

/** The App's receiver of one asynchronous teksystemd call's reply. */
oneway interface ISystemdCallback {
    /** The encoded protocol frame ("response" or "failure") of the call; delivered at most once. */
    void onFrame(String frame);
}
