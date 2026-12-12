package android.os;

/** Compile-time stub. The runtime uses the framework class on the boot classpath. */
public final class ServiceManager {
    private ServiceManager() {
    }

    public static IBinder getService(String name) {
        throw new RuntimeException("Stub!");
    }
}
