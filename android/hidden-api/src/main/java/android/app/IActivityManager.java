package android.app;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/** Compile-time subset of the device's IActivityManager. */
public interface IActivityManager extends IInterface {
    ContentProviderHolder getContentProviderExternal(String name, int userId, IBinder token)
            throws RemoteException;

    ContentProviderHolder getContentProviderExternal(String name, int userId, IBinder token,
            String tag) throws RemoteException;

    void removeContentProviderExternal(String name, IBinder token) throws RemoteException;

    void removeContentProviderExternalAsUser(String name, IBinder token, int userId)
            throws RemoteException;

    void registerUidObserver(IUidObserver observer, int which, int cutpoint, String callingPackage)
            throws RemoteException;

    abstract class Stub extends Binder implements IActivityManager {
        public Stub() {
            throw new RuntimeException("Stub!");
        }

        public static IActivityManager asInterface(IBinder binder) {
            throw new RuntimeException("Stub!");
        }
    }
}
