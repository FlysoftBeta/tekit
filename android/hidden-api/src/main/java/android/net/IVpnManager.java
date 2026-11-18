package android.net;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;
import java.util.List;

/** Compile-time subset of the device's IVpnManager. */
public interface IVpnManager extends IInterface {
    boolean setAlwaysOnVpnPackage(int userId, String packageName, boolean lockdown,
            List<String> lockdownAllowlist) throws RemoteException;

    String getAlwaysOnVpnPackage(int userId) throws RemoteException;

    boolean isVpnLockdownEnabled(int userId) throws RemoteException;

    List<String> getVpnLockdownAllowlist(int userId) throws RemoteException;

    abstract class Stub extends Binder implements IVpnManager {
        public Stub() {
            throw new RuntimeException("Stub!");
        }

        public static IVpnManager asInterface(IBinder binder) {
            throw new RuntimeException("Stub!");
        }
    }
}
