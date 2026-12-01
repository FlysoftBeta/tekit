package android.content.pm;

import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/** Compile-time subset of the device's IPackageDeleteObserver2. */
public interface IPackageDeleteObserver2 extends IInterface {
    void onUserActionRequired(Intent intent) throws RemoteException;

    void onPackageDeleted(String packageName, int returnCode, String msg) throws RemoteException;

    abstract class Stub extends Binder implements IPackageDeleteObserver2 {
        public Stub() {
            throw new RuntimeException("Stub!");
        }

        public static IPackageDeleteObserver2 asInterface(IBinder binder) {
            throw new RuntimeException("Stub!");
        }

        @Override
        public IBinder asBinder() {
            throw new RuntimeException("Stub!");
        }
    }
}
