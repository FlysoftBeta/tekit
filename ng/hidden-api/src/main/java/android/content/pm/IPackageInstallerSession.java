package android.content.pm;

import android.os.IInterface;

/**
 * Compile-time subset of the device's IPackageInstallerSession. Only the type is needed: the raw
 * binder is wrapped in the public {@link PackageInstaller.Session}, which speaks the version's write
 * protocol.
 */
public interface IPackageInstallerSession extends IInterface {
}
