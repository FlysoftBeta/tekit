package android.app;

import android.content.pm.ParceledListSlice;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/** Compile-time subset of IActivityTaskManager ("activity_task"), Android 10 and later. */
public interface IActivityTaskManager extends IInterface {
    ParceledListSlice getRecentTasks(int maxNum, int flags, int userId) throws RemoteException;

    int startActivityFromRecents(int taskId, Bundle options) throws RemoteException;

    boolean removeTask(int taskId) throws RemoteException;

    abstract class Stub extends Binder implements IActivityTaskManager {
        public Stub() {
            throw new RuntimeException("Stub!");
        }

        public static IActivityTaskManager asInterface(IBinder binder) {
            throw new RuntimeException("Stub!");
        }
    }
}
