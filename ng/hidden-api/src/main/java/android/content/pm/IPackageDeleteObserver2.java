package android.content.pm;

import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/** Compile-time stub. */
public interface IPackageDeleteObserver2 extends IInterface {
    void onUserActionRequired(Intent intent) throws RemoteException;

    void onPackageDeleted(String packageName, int returnCode, String message) throws RemoteException;

    abstract class Stub extends Binder implements IPackageDeleteObserver2 {
        public static IPackageDeleteObserver2 asInterface(IBinder obj) {
            throw new RuntimeException("Stub!");
        }

        @Override
        public IBinder asBinder() {
            return this;
        }
    }
}
