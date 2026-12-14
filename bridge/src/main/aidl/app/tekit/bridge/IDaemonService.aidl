package app.tekit.bridge;

import android.os.ParcelFileDescriptor;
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

    /**
     * Companion role: offers the primary user's TUN under [token]. An offer with the token the
     * daemon currently holds closes the received descriptor and keeps the held one; a different
     * token replaces the held descriptor. The daemon owns the received descriptor from this call
     * on in either case, and the caller keeps its own descriptor. The reply frame goes to
     * [callback].
     */
    oneway void offerCompanionTun(String token, in ParcelFileDescriptor tun, IDaemonCallback callback);

    /**
     * Primary role: writes a new duplicate of the held TUN into tun[0]; the daemon keeps its held
     * descriptor for later takes and the caller closes the returned descriptor. The caller passes
     * a one-element array. Returns an encoded protocol frame whose success result carries the
     * `app.tekit.protocol.CompanionTunTake` token of the TUN; no held TUN is NOT_FOUND.
     */
    String takeCompanionTun(out ParcelFileDescriptor[] tun);

    /**
     * Primary or companion role: withdraws the held TUN. The daemon closes and clears its
     * descriptor; the reply frame goes to [callback].
     */
    oneway void withdrawCompanionTun(IDaemonCallback callback);

    /**
     * Primary role: resolves the owner of one connection through the main-user companion App.
     * Returns the owning package, or null when no owner is known or the lookup is unavailable.
     */
    String resolveCompanionOwner(int protocol, String sourceIp, int sourcePort, String targetIp,
            int targetPort);

    /**
     * Reports every completed AI-key hold through [callback] until the daemon stops or the App dies.
     * Frames carry the measured hold length; the App owns what a hold means. A device that cannot be
     * read answers with an error frame, so the App can tell that apart from a short tap.
     */
    oneway void startKeyEvents(IDaemonCallback callback);
}
