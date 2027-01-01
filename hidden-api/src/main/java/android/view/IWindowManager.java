package android.view;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/** Compile-time subset of IWindowManager ("window"): what the display-density commands call. */
public interface IWindowManager extends IInterface {
    int getBaseDisplayDensity(int displayId) throws RemoteException;

    int getInitialDisplayDensity(int displayId) throws RemoteException;

    void setForcedDisplayDensityForUser(int displayId, int density, int userId)
            throws RemoteException;

    void clearForcedDisplayDensityForUser(int displayId, int userId) throws RemoteException;

    void getInitialDisplaySize(int displayId, android.graphics.Point size) throws RemoteException;

    abstract class Stub extends Binder implements IWindowManager {
        public Stub() {
            throw new RuntimeException("Stub!");
        }

        public static IWindowManager asInterface(IBinder binder) {
            throw new RuntimeException("Stub!");
        }
    }
}
