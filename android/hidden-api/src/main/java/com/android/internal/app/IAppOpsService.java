package com.android.internal.app;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/** Compile-time subset of the device's IAppOpsService. */
public interface IAppOpsService extends IInterface {
    void setMode(int code, int uid, String packageName, int mode) throws RemoteException;

    abstract class Stub extends Binder implements IAppOpsService {
        public Stub() {
            throw new RuntimeException("Stub!");
        }

        public static IAppOpsService asInterface(IBinder binder) {
            throw new RuntimeException("Stub!");
        }
    }
}
