package android.view;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/** Compile-time stub for the display-density calls used by the daemon. */
public interface IWindowManager extends IInterface {
    int getBaseDisplayDensity(int displayId) throws RemoteException;

    int getInitialDisplayDensity(int displayId) throws RemoteException;

    void setForcedDisplayDensityForUser(int displayId, int density, int userId)
            throws RemoteException;

    void clearForcedDisplayDensityForUser(int displayId, int userId) throws RemoteException;

    abstract class Stub extends Binder implements IWindowManager {
        public static IWindowManager asInterface(IBinder obj) {
            throw new RuntimeException("Stub!");
        }

        @Override
        public IBinder asBinder() {
            return this;
        }
    }
}
