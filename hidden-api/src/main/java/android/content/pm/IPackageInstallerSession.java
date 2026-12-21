package android.content.pm;

import android.os.IInterface;
import android.os.RemoteException;

/** The client can close the raw Binder if constructing {@link PackageInstaller.Session} fails. */
public interface IPackageInstallerSession extends IInterface {
    void close() throws RemoteException;
}
