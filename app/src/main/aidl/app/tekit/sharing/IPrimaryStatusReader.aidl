package app.tekit.sharing;

/** The saved auto-activation and VPN preferences, or an empty array while unavailable. */
interface IPrimaryStatusReader {
    long[] readPreferences();
}
