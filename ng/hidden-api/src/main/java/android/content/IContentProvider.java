package android.content;

import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/** Compile-time stub for call(). CRUD methods are invoked reflectively. */
public interface IContentProvider extends IInterface {
    Bundle call(String callingPackage, String authority, String method, String arg, Bundle extras)
            throws RemoteException;

    Bundle call(String callingPackage, String method, String arg, Bundle extras)
            throws RemoteException;

    Bundle call(AttributionSource source, String authority, String method, String arg, Bundle extras)
            throws RemoteException;

    abstract class Stub extends Binder implements IContentProvider {
        public static IContentProvider asInterface(IBinder obj) {
            throw new RuntimeException("Stub!");
        }

        @Override
        public IBinder asBinder() {
            return this;
        }
    }
}
