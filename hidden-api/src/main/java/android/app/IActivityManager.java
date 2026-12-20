package android.app;

import android.content.Intent;
import android.content.pm.ParceledListSlice;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

import java.util.List;

/** Compile-time subset of the device's IActivityManager ("activity"). */
public interface IActivityManager extends IInterface {
    ContentProviderHolder getContentProviderExternal(String name, int userId, IBinder token)
            throws RemoteException;

    ContentProviderHolder getContentProviderExternal(String name, int userId, IBinder token,
            String tag) throws RemoteException;

    void removeContentProviderExternal(String name, IBinder token) throws RemoteException;

    void removeContentProviderExternalAsUser(String name, IBinder token, int userId)
            throws RemoteException;

    List<ActivityManager.RunningAppProcessInfo> getRunningAppProcesses() throws RemoteException;

    void killApplicationProcess(String processName, int uid) throws RemoteException;

    void killUid(int appId, int userId, String reason) throws RemoteException;

    ParceledListSlice getRecentTasks(int maxNum, int flags, int userId) throws RemoteException;

    int startActivityFromRecents(int taskId, Bundle options) throws RemoteException;

    /** Android 9 AIDL. The result describes dispatch, not the state of the target window. */
    int startActivityAsUser(IApplicationThread caller, String callingPackage, Intent intent,
            String resolvedType, IBinder resultTo, String resultWho, int requestCode, int startFlags,
            ProfilerInfo profilerInfo, Bundle options, int userId) throws RemoteException;

    boolean removeTask(int taskId) throws RemoteException;

    /** Android 9 AIDL: boolean startUserInBackground(int userid). */
    boolean startUserInBackground(int userId) throws RemoteException;

    abstract class Stub extends Binder implements IActivityManager {
        public Stub() {
            throw new RuntimeException("Stub!");
        }

        public static IActivityManager asInterface(IBinder binder) {
            throw new RuntimeException("Stub!");
        }
    }
}
