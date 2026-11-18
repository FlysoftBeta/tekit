package app.tekit.bridge;

/** Implemented by the App; receives protocol events (e.g. "eng.topology"). */
oneway interface IEngListener {
    void onEvent(String name, String payloadJson);
}
