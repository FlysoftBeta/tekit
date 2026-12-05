package android.content;

import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/**
 * Compile-time subset of the device's IIntentSender. The {@code send} signature is the API 28 one
 * (oneway, with the {@code whitelistToken} IBinder as the fourth parameter); teksystemd subclasses
 * {@link Stub} to receive a PackageInstaller session's commit result without an ActivityManager
 * ProcessRecord, so the parameter list must match the device's binder exactly.
 */
public interface IIntentSender extends IInterface {
    void send(int code, Intent intent, String resolvedType, IBinder whitelistToken,
            IIntentReceiver finishedReceiver, String requiredPermission, Bundle options)
            throws RemoteException;

    abstract class Stub extends Binder implements IIntentSender {
        public Stub() {
            throw new RuntimeException("Stub!");
        }

        public static IIntentSender asInterface(IBinder binder) {
            throw new RuntimeException("Stub!");
        }

        @Override
        public IBinder asBinder() {
            throw new RuntimeException("Stub!");
        }
    }
}
