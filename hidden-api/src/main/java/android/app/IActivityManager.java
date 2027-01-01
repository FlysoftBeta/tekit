package android.app;

import android.content.pm.ParceledListSlice;
import android.graphics.Rect;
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
    void setTaskWindowingMode(int taskId, int windowingMode, boolean toTop) throws RemoteException;
    void resizeTask(int taskId, Rect bounds, int resizeMode) throws RemoteException;
    void resizeStack(int stackId, Rect bounds, boolean allowResizeInDockedMode,
            boolean preserveWindows, boolean animate, int animationDuration) throws RemoteException;
    void moveTaskToStack(int taskId, int stackId, boolean toTop) throws RemoteException;
    void moveTaskToFront(int taskId, int flags, Bundle options) throws RemoteException;
    boolean setTaskWindowingModeSplitScreenPrimary(int taskId, int createMode, boolean toTop,
            boolean animate, Rect initialBounds, boolean showRecents) throws RemoteException;
    void dismissSplitScreenMode(boolean toTop) throws RemoteException;
    void resizeDockedStack(Rect dockedBounds, Rect tempDockedTaskBounds, Rect tempDockedTaskInsetBounds,
            Rect tempOtherTaskBounds, Rect tempOtherTaskInsetBounds) throws RemoteException;

    boolean removeTask(int taskId) throws RemoteException;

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
