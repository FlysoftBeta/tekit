package app.tekit.adb

import android.content.ComponentName
import android.content.Context
import android.content.pm.IPackageManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Looper
import android.os.ServiceManager
import android.os.UserManager
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.io.File
import java.lang.reflect.InvocationTargetException
import kotlin.system.exitProcess

/** uid-1000 entrypoint launched by bootstrap's engineering-mode script. */
object ProfileProvisionMain {
    @JvmStatic
    fun main(args: Array<String>) {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
        try {
            val userId = ManagedProfileProvisioner.provision(ShellContext.systemContext())
            Log.i(TAG, "Companion profile user $userId is ready")
        } catch (failure: Throwable) {
            Log.e(TAG, "profile provision failed: ${failure.describe()}", failure)
            System.err.println("$TAG: profile provision failed: ${failure.describe()}")
            exitProcess(1)
        }
        exitProcess(0)
    }

    private const val TAG = "tekit-profile"
}

/** Creates/adopts the one tekit managed profile and installs the existing APK into it. */
internal object ManagedProfileProvisioner {
    private const val TAG = "tekit-adb"

    fun provision(context: Context): Int {
        val users = context.getSystemService(UserManager::class.java)
            ?: throw BootstrapFailure("the user manager is unavailable")
        val managedFlag = managedProfileFlag()
        val profiles = profiles(users)
        val owned = profiles.filter {
            stringField(it, "name") == Endpoints.COMPANION_PROFILE_NAME &&
                intField(it, "flags") and managedFlag != 0
        }
        if (owned.size > 1) {
            throw BootstrapFailure("more than one tekit Companion profile exists")
        }
        val profile = owned.singleOrNull() ?: run {
            val foreign = profiles.filter {
                intField(it, "flags") and managedFlag != 0
            }
            if (foreign.isNotEmpty()) {
                throw BootstrapFailure(
                    "a different managed profile already exists; refusing to adopt or modify it",
                )
            }
            val facts = context.packageManager.getInstalledPackages(0).map { info ->
                ProfilePackageFact(
                    name = info.packageName.orEmpty(),
                    flags = info.applicationInfo?.flags ?: 0,
                )
            }
            createProfile(users, managedFlag, ManagedProfilePackagePolicy.disallowedPackages(facts))
        }
        val userId = intField(profile, "id")
        if (userId <= 0) throw BootstrapFailure("the Companion profile has invalid user id $userId")
        installExisting(userId)
        enableCompanionLauncher(userId)
        Log.i(TAG, "Companion profile user $userId is ready")
        return userId
    }

    private fun profiles(users: UserManager): List<Any> = try {
        val method = UserManager::class.java.getMethod("getProfiles", Int::class.javaPrimitiveType)
        @Suppress("UNCHECKED_CAST")
        method.invoke(users, Endpoints.USER_ID) as List<Any>
    } catch (failure: ReflectiveOperationException) {
        throw BootstrapFailure("cannot read Android profiles: ${failure.cause?.describe() ?: failure.describe()}", failure)
    }

    private fun managedProfileFlag(): Int = try {
        val type = Class.forName("android.content.pm.UserInfo")
        type.getField("FLAG_MANAGED_PROFILE").getInt(null)
    } catch (failure: ReflectiveOperationException) {
        throw BootstrapFailure("cannot read UserInfo.FLAG_MANAGED_PROFILE: ${failure.describe()}", failure)
    }

    private fun createProfile(users: UserManager, managedFlag: Int, disallowed: List<String>): Any {
        val fourArgument = arrayOf(
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Array<String>::class.java,
        )
        val fiveArgument = arrayOf(
            String::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Array<String>::class.java,
        )
        val signatures = if (profileCreationPrefersUserType(Build.VERSION.SDK_INT)) {
            listOf(fiveArgument, fourArgument)
        } else {
            listOf(fourArgument, fiveArgument)
        }
        var method: java.lang.reflect.Method? = null
        var withUserType = false
        for (signature in signatures) {
            method = try {
                UserManager::class.java.getMethod("createProfileForUserEvenWhenDisallowed", *signature)
            } catch (_: ReflectiveOperationException) {
                null
            }
            if (method != null) {
                withUserType = signature === fiveArgument
                break
            }
        }
        val resolved = method ?: throw BootstrapFailure(
            "this Android release has no createProfileForUserEvenWhenDisallowed",
        )
        return try {
            val created = if (withUserType) {
                resolved.invoke(
                    users,
                    Endpoints.COMPANION_PROFILE_NAME,
                    USER_TYPE_PROFILE_MANAGED,
                    managedFlag,
                    Endpoints.USER_ID,
                    disallowed.toTypedArray(),
                )
            } else {
                resolved.invoke(
                    users,
                    Endpoints.COMPANION_PROFILE_NAME,
                    managedFlag,
                    Endpoints.USER_ID,
                    disallowed.toTypedArray(),
                )
            }
            created ?: throw BootstrapFailure("createProfileForUserEvenWhenDisallowed returned no profile")
        } catch (failure: InvocationTargetException) {
            val cause = failure.targetException ?: failure
            throw BootstrapFailure("could not create the Companion profile: ${cause.describe()}", cause)
        } catch (failure: ReflectiveOperationException) {
            throw BootstrapFailure("could not create the Companion profile: ${failure.describe()}", failure)
        }
    }

    private fun installExisting(userId: Int) {
        val packageManager = IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
            ?: throw BootstrapFailure("the package service is unavailable")
        try {
            val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                packageManager.installExistingPackageAsUser(
                    Endpoints.APP_PACKAGE,
                    userId,
                    0,
                    INSTALL_REASON_UNKNOWN,
                    null,
                )
            } else {
                packageManager.installExistingPackageAsUser(
                    Endpoints.APP_PACKAGE,
                    userId,
                    0,
                    INSTALL_REASON_UNKNOWN,
                )
            }
            if (result != INSTALL_SUCCEEDED) {
                throw BootstrapFailure(
                    "installExistingPackageAsUser refused ${Endpoints.APP_PACKAGE} for user " +
                        "$userId with status $result",
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(Endpoints.APP_PACKAGE, 0L, userId)
            } else {
                packageManager.getPackageInfo(Endpoints.APP_PACKAGE, 0, userId)
            }
        } catch (failure: BootstrapFailure) {
            throw failure
        } catch (failure: Exception) {
            throw BootstrapFailure(
                "installExistingPackageAsUser failed for ${Endpoints.APP_PACKAGE} in Companion user " +
                    "$userId: ${failure.describe()}",
                failure,
            )
        }
        Log.i(TAG, "installed existing ${Endpoints.APP_PACKAGE} in user $userId")
    }

    private fun enableCompanionLauncher(userId: Int) {
        val packageManager = IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
            ?: throw BootstrapFailure("the package service is unavailable")
        val component = ComponentName(Endpoints.APP_PACKAGE, Endpoints.COMPANION_LAUNCHER)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                packageManager.setComponentEnabledSetting(component, COMPONENT_ENABLED, DONT_KILL_APP, userId, "android")
            } else {
                packageManager.setComponentEnabledSetting(component, COMPONENT_ENABLED, DONT_KILL_APP, userId)
            }
        } catch (failure: Exception) {
            throw BootstrapFailure("could not enable the Companion launcher: ${failure.describe()}", failure)
        }
    }

    private fun intField(target: Any, name: String): Int = try {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.getInt(target)
    } catch (failure: ReflectiveOperationException) {
        throw BootstrapFailure("cannot read UserInfo.$name: ${failure.describe()}", failure)
    }

    private fun stringField(target: Any, name: String): String? = try {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target) as? String
    } catch (failure: ReflectiveOperationException) {
        throw BootstrapFailure("cannot read UserInfo.$name: ${failure.describe()}", failure)
    }

    private const val COMPONENT_ENABLED = 1
    private const val DONT_KILL_APP = 1
    private const val INSTALL_REASON_UNKNOWN = 0
    private const val INSTALL_SUCCEEDED = 1
    private const val USER_TYPE_PROFILE_MANAGED = "android.os.usertype.profile.MANAGED"
}

/** Android 11 added the managed user-type argument; older releases use the four-argument call. */
internal fun profileCreationPrefersUserType(sdk: Int): Boolean = sdk >= 30

/** Bootstrap's uid-1000 handoff through the vendor engineering-mode Adb shell page. */
internal object ProfileProvisionChannel {
    private const val SCRIPT = "profile.sh"
    private const val STARTED = "profile.started"
    private const val STATUS = "profile.status"
    private const val LOG = "profile.log"
    private const val COMMAND = "/system/bin/sh ${EngineeringModeRunner.DIR}/$SCRIPT"

    fun provision(systemContext: Context) {
        val info = try {
            systemContext.packageManager.getPackageInfo(Endpoints.APP_PACKAGE, 0)
        } catch (failure: PackageManager.NameNotFoundException) {
            throw BootstrapFailure("installed App metadata is unavailable: ${failure.describe()}", failure)
        }
        val sourceDir = info.applicationInfo?.sourceDir
            ?: throw BootstrapFailure("the installed App has no sourceDir")
        val quoted = "'${sourceDir.replace("'", "'\\''")}'"
        val script = buildString {
            appendLine("#!/system/bin/sh")
            appendLine("exec >${path(LOG)} 2>&1")
            appendLine("echo started > ${path(STARTED)}")
            appendLine("CLASSPATH=$quoted")
            appendLine("export CLASSPATH")
            appendLine("/system/bin/app_process /system/bin --nice-name=tekit-profile app.tekit.adb.ProfileProvisionMain")
            appendLine("rc=$?")
            appendLine("echo \"rc=\$rc\" > ${path(STATUS)}")
            appendLine("exit \$rc")
        }
        EngineeringModeRunner.open()
        EngineeringModeRunner.submit(
            command = COMMAND,
            scriptPath = path(SCRIPT),
            script = script,
            stalePaths = listOf(path(STARTED), path(STATUS), path(LOG)),
            awaitResult = { awaitResult() },
            failureDetail = {
                "\n${path(LOG)} tail:\n" + EngineeringModeRunner.logTail(path(LOG), 40)
            },
        )
    }

    private fun awaitResult() {
        val started = File(path(STARTED))
        val status = File(path(STATUS))
        val deadline = System.currentTimeMillis() + EngineeringModeRunner.COMMAND_TIMEOUT_MS
        while (true) {
            if (status.isFile) {
                val rc = Regex("""\brc=(-?\d+)""")
                    .find(EngineeringModeRunner.readText(status))?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: throw BootstrapFailure("${path(STATUS)} does not contain rc=")
                if (rc != 0) {
                    throw BootstrapFailure(
                        "profile provisioning finished with rc=$rc\n${path(LOG)} tail:\n" +
                            EngineeringModeRunner.logTail(path(LOG), 40),
                    )
                }
                return
            }
            if (System.currentTimeMillis() >= deadline) {
                throw BootstrapFailure(
                    if (started.isFile) {
                        "profile provisioning did not finish within ${EngineeringModeRunner.COMMAND_TIMEOUT_MS} ms"
                    } else {
                        "the Adb shell page did not run \"$COMMAND\""
                    } + "\n${path(LOG)} tail:\n" +
                        EngineeringModeRunner.logTail(path(LOG), 40),
                )
            }
            try {
                Thread.sleep(200)
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                throw BootstrapFailure("interrupted while waiting for profile provisioning", failure)
            }
        }
    }

    private fun path(name: String): String = "${EngineeringModeRunner.DIR}/$name"
}
