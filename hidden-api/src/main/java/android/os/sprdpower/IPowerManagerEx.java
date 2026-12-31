package android.os.sprdpower;

import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/** Compile-time subset of the C8's SPRD power service. */
public interface IPowerManagerEx extends IInterface {
    int getAppPowerSaveConfigWithType(String packageName, int type) throws RemoteException;

    boolean setAppPowerSaveConfigWithType(String packageName, int type, int value)
            throws RemoteException;

    abstract class Stub {
        public static IPowerManagerEx asInterface(IBinder binder) {
            throw new RuntimeException("Stub!");
        }
    }
}
