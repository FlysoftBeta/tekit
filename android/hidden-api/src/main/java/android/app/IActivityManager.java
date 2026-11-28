package android.app;

import android.content.pm.ParceledListSlice;
import android.os.Binder;
import android.os.Bundle;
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

    /** Android 9 only; Android 10 moved the task methods to IActivityTaskManager. */
    ParceledListSlice getRecentTasks(int maxNum, int flags, int userId) throws RemoteException;

    int startActivityFromRecents(int taskId, Bundle options) throws RemoteException;

    boolean removeTask(int taskId) throws RemoteException;

    abstract class Stub extends Binder implements IActivityManager {
        public Stub() {
            throw new RuntimeException("Stub!");
        }

        public static IActivityManager asInterface(IBinder binder) {
            throw new RuntimeException("Stub!");
        }
    }
}
