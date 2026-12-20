package android.app.admin;

import android.content.ComponentName;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/** Compile-time subset of Android 9's device policy service. */
public interface IDevicePolicyManager extends IInterface {
    ComponentName getProfileOwner(int userId) throws RemoteException;

    boolean isAdminActive(ComponentName admin, int userId) throws RemoteException;

    boolean isProvisioningAllowed(String action, String packageName) throws RemoteException;

    void setActiveAdmin(ComponentName admin, boolean refreshing, int userId) throws RemoteException;

    boolean setProfileOwner(ComponentName admin, String ownerName, int userId) throws RemoteException;

    abstract class Stub extends Binder implements IDevicePolicyManager {
        public static IDevicePolicyManager asInterface(IBinder binder) {
            throw new RuntimeException("Stub!");
        }
    }
}
