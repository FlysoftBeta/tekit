package android.content.pm;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;

/**
 * Compile-time subset of the device's IPackageInstallerSession. teksystemd does not call its methods
 * directly — it wraps the binder in the public {@link PackageInstaller.Session}, which speaks the
 * version's write protocol (FileBridge on API 28) — so only the type is needed here.
 */
public interface IPackageInstallerSession extends IInterface {
    abstract class Stub extends Binder implements IPackageInstallerSession {
        public Stub() {
            throw new RuntimeException("Stub!");
        }

        public static IPackageInstallerSession asInterface(IBinder binder) {
            throw new RuntimeException("Stub!");
        }

        @Override
        public IBinder asBinder() {
            throw new RuntimeException("Stub!");
        }
    }
}
