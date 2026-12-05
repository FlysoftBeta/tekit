package android.content.pm;

import android.content.IntentSender;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;

/**
 * Compile-time subset of the device's IPackageInstallerSession (API 28). Writing by handing the
 * service an already-open read-only fd through {@code write} avoids the FileBridge streaming the
 * public wrapper uses; this interface has no {@code fsync} on this version.
 */
public interface IPackageInstallerSession extends IInterface {
    void write(String name, long offsetBytes, long lengthBytes, ParcelFileDescriptor fd)
            throws RemoteException;

    void commit(IntentSender statusReceiver, boolean forTransferred) throws RemoteException;

    void abandon() throws RemoteException;

    void close() throws RemoteException;

    abstract class Stub extends Binder implements IPackageInstallerSession {
        public Stub() {
            throw new RuntimeException("Stub!");
        }

        public static IPackageInstallerSession asInterface(IBinder binder) {
            throw new RuntimeException("Stub!");
        }

        @Override
        public IBinder asBinder() {
            throw new RuntimeException("Stub!");
        }
    }
}
