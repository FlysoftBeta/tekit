package android.content.pm;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/** Compile-time subset of the device's IPackageInstaller (API 28: createSession has no tag). */
public interface IPackageInstaller extends IInterface {
    int createSession(PackageInstaller.SessionParams params, String installerPackageName, int userId)
            throws RemoteException;

    void abandonSession(int sessionId) throws RemoteException;

    IPackageInstallerSession openSession(int sessionId) throws RemoteException;

    abstract class Stub extends Binder implements IPackageInstaller {
        public Stub() {
            throw new RuntimeException("Stub!");
        }

        public static IPackageInstaller asInterface(IBinder binder) {
            throw new RuntimeException("Stub!");
        }

        @Override
        public IBinder asBinder() {
            throw new RuntimeException("Stub!");
        }
    }
}
