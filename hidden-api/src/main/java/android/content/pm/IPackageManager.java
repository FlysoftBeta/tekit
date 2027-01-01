package android.content.pm;

import android.content.ComponentName;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;
import java.util.List;

/** Compile-time subset of the device's IPackageManager ("package"). */
public interface IPackageManager extends IInterface {
    int getPackageUid(String packageName, int flags, int userId) throws RemoteException;

    int getPackageUid(String packageName, long flags, int userId) throws RemoteException;
    String[] getPackagesForUid(int uid) throws RemoteException;

    PackageInfo getPackageInfo(String packageName, int flags, int userId) throws RemoteException;

    PackageInfo getPackageInfo(String packageName, long flags, int userId) throws RemoteException;
    ParceledListSlice queryIntentActivities(Intent intent, String resolvedType, int flags, int userId)
            throws RemoteException;

    void deletePackageVersioned(VersionedPackage versionedPackage, IPackageDeleteObserver2 observer,
            int userId, int flags) throws RemoteException;

    void setApplicationEnabledSetting(String packageName, int newState, int flags, int userId,
            String callingPackage) throws RemoteException;

    int getApplicationEnabledSetting(String packageName, int userId) throws RemoteException;

    boolean setApplicationHiddenSettingAsUser(String packageName, boolean hidden, int userId)
            throws RemoteException;

    boolean getApplicationHiddenSettingAsUser(String packageName, int userId) throws RemoteException;

    int installExistingPackageAsUser(String packageName, int userId, int installFlags,
            int installReason) throws RemoteException;

    int installExistingPackageAsUser(String packageName, int userId, int installFlags,
            int installReason, List<String> whiteListedPermissions) throws RemoteException;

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
