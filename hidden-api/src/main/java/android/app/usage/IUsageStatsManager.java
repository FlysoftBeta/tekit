package android.app.usage;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/** Compile-time subset of IUsageStatsManager ("usagestats"). */
public interface IUsageStatsManager extends IInterface {
    UsageEvents queryEventsForUser(long beginTime, long endTime, int userId,
            String callingPackage) throws RemoteException;

    abstract class Stub extends Binder implements IUsageStatsManager {
        public Stub() {
            throw new RuntimeException("Stub!");
        }

        public static IUsageStatsManager asInterface(IBinder binder) {
            throw new RuntimeException("Stub!");
        }
    }
}
