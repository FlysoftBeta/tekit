package android.content.pm;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/** Compile-time stub for the package-manager binder handed over by the App. */
public interface IPackageManager extends IInterface {
    IPackageInstaller getPackageInstaller() throws RemoteException;

    PackageInfo getPackageInfo(String packageName, int flags, int userId) throws RemoteException;

    PackageInfo getPackageInfo(String packageName, long flags, int userId) throws RemoteException;

    int getPackageUid(String packageName, int flags, int userId) throws RemoteException;

    int getPackageUid(String packageName, long flags, int userId) throws RemoteException;

    void deletePackageVersioned(
            VersionedPackage versionedPackage,
            IPackageDeleteObserver2 observer,
            int userId,
            int flags
    ) throws RemoteException;

    void setApplicationEnabledSetting(String packageName, int newState, int flags, int userId)
            throws RemoteException;

    void setApplicationEnabledSetting(
            String packageName,
            int newState,
            int flags,
            int userId,
            String callingPackage
    ) throws RemoteException;

    int getApplicationEnabledSetting(String packageName, int userId) throws RemoteException;

    abstract class Stub extends Binder implements IPackageManager {
        public static IPackageManager asInterface(IBinder obj) {
            throw new RuntimeException("Stub!");
        }

        @Override
        public IBinder asBinder() {
            return this;
        }
    }
}
