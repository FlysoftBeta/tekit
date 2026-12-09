package android.os;

/** Compile-time subset of the device's IUserManager (Android 9 shape). */
public interface IUserManager extends IInterface {
    void setUserRestriction(String key, boolean value, int userId) throws RemoteException;

    Bundle getUserRestrictions(int userId) throws RemoteException;

    abstract class Stub extends Binder implements IUserManager {
        public Stub() {
            throw new RuntimeException("Stub!");
        }

        public static IUserManager asInterface(IBinder binder) {
            throw new RuntimeException("Stub!");
        }
    }
}
