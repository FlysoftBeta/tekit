package android.content.pm;

import android.content.ComponentName;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/** Compile-time subset of the device's IPackageManager ("package"). */
public interface IPackageManager extends IInterface {
    int getPackageUid(String packageName, int flags, int userId) throws RemoteException;

    int getPackageUid(String packageName, long flags, int userId) throws RemoteException;

    PackageInfo getPackageInfo(String packageName, int flags, int userId) throws RemoteException;

    PackageInfo getPackageInfo(String packageName, long flags, int userId) throws RemoteException;

    /** Android 9 AIDL: ParceledListSlice getInstalledPackages(int flags, in int userId). */
    ParceledListSlice getInstalledPackages(int flags, int userId) throws RemoteException;

    /** Android 9 AIDL: boolean hasSystemFeature(String name, int version). */
    boolean hasSystemFeature(String name, int version) throws RemoteException;

    /** Android 9 AIDL: install the device's existing package for a single user. */
    int installExistingPackageAsUser(String packageName, int userId, int installFlags,
            int installReason) throws RemoteException;

    void deletePackageVersioned(VersionedPackage versionedPackage, IPackageDeleteObserver2 observer,
            int userId, int flags) throws RemoteException;

    void setApplicationEnabledSetting(String packageName, int newState, int flags, int userId,
            String callingPackage) throws RemoteException;

    int getApplicationEnabledSetting(String packageName, int userId) throws RemoteException;

    void setComponentEnabledSetting(ComponentName componentName, int newState, int flags, int userId)
            throws RemoteException;

    void setComponentEnabledSetting(ComponentName componentName, int newState, int flags, int userId,
            String callingPackage) throws RemoteException;

    int getComponentEnabledSetting(ComponentName componentName, int userId) throws RemoteException;

    IPackageInstaller getPackageInstaller() throws RemoteException;

    abstract class Stub extends Binder implements IPackageManager {
        public Stub() {
            throw new RuntimeException("Stub!");
        }

        public static IPackageManager asInterface(IBinder binder) {
            throw new RuntimeException("Stub!");
        }
    }
}
