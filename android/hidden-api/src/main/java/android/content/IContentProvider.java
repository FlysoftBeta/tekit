package android.content;

import android.os.Bundle;
import android.os.IInterface;
import android.os.RemoteException;

/** Compile-time subset of the device's IContentProvider. */
public interface IContentProvider extends IInterface {
    Bundle call(String callingPackage, String method, String arg, Bundle extras)
            throws RemoteException;

    Bundle call(String callingPackage, String authority, String method, String arg, Bundle extras)
            throws RemoteException;

    Bundle call(AttributionSource attributionSource, String authority, String method, String arg,
            Bundle extras) throws RemoteException;
}
