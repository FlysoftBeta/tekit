package app.tekit.daemon.system

import app.tekit.daemon.DaemonCallDispatcher
import app.tekit.daemon.DaemonCaller
import app.tekit.daemon.FileHandlers
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.Handlers
import app.tekit.protocol.InstalledPackageVersion
import app.tekit.protocol.Methods
import app.tekit.protocol.PackageVersionsParams
import app.tekit.protocol.RpcException
import app.tekit.protocol.decodeResult
import app.tekit.protocol.encodeJson
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class PackageVersionHandlersTest {
    @Test
    fun primaryGetsFullVersionsAndExplicitAbsenceFromThePackageService() = runBlocking {
        val installed = InstalledPackageVersion(4_294_967_410L, "1.3")
        val read = mutableListOf<String>()
        val dispatcher = dispatcher {
            PackageVersionLookup { packageName ->
                read += packageName
                if (packageName == ABSENT_PACKAGE) {
                    throw RpcException(ErrorCode.NOT_FOUND, "package absent")
                }
                installed
            }
        }

        val result = query(dispatcher, listOf(ABSENT_PACKAGE, PRESENT_PACKAGE)) as Frame.Response
        assertEquals(
            mapOf(ABSENT_PACKAGE to null, PRESENT_PACKAGE to installed),
            Methods.PackageVersions.decodeResult(result.result).versions,
        )
        assertEquals(listOf(ABSENT_PACKAGE, PRESENT_PACKAGE), read)
    }

    @Test
    fun validatesTheWholeBatchBeforeResolvingThePackageService() = runBlocking {
        val dispatcher = dispatcher { error("an invalid request resolved the package service") }
        val invalid = listOf(
            emptyList(),
            (0..PackageVersionsParams.MAX_PACKAGES).map { "com.example.app$it" },
            listOf(PRESENT_PACKAGE, " \t"),
            listOf(PRESENT_PACKAGE, Endpoints.APP_PACKAGE),
            listOf(PRESENT_PACKAGE, PRESENT_PACKAGE),
        )

        for (names in invalid) {
            val result = query(dispatcher, names) as Frame.Failure
            assertEquals(ErrorCode.BAD_REQUEST, result.error.code)
        }
    }

    @Test
    fun acceptsTheMaximumNumberOfPackages() = runBlocking {
        val installed = InstalledPackageVersion(1L, "1.0")
        val names = (0 until PackageVersionsParams.MAX_PACKAGES).map { "com.example.app$it" }
        val dispatcher = dispatcher { PackageVersionLookup { installed } }

        val result = query(dispatcher, names) as Frame.Response
        assertEquals(
            names.associateWith { installed },
            Methods.PackageVersions.decodeResult(result.result).versions,
        )
    }

    @Test
    fun propagatesQueryFailuresEvenAfterFindingAnInstalledPackage() = runBlocking {
        for (code in listOf(ErrorCode.UNAVAILABLE, ErrorCode.PERMISSION_DENIED, ErrorCode.INTERNAL)) {
            val failure = RpcException(code, "package query failed")
            val dispatcher = dispatcher {
                PackageVersionLookup { packageName ->
                    if (packageName == ABSENT_PACKAGE) throw failure
                    InstalledPackageVersion(1L, "1.0")
                }
            }

            val result = query(dispatcher, listOf(PRESENT_PACKAGE, ABSENT_PACKAGE)) as Frame.Failure
            assertEquals(failure.toError(), result.error)
        }
    }

    @Test
    fun reportsWhenThePackageServiceIsUnavailable() = runBlocking {
        val result = query(dispatcher { null }, listOf(PRESENT_PACKAGE)) as Frame.Failure
        assertEquals(ErrorCode.UNAVAILABLE, result.error.code)
    }

    @Test
    fun companionCannotQueryPackageVersions() = runBlocking {
        val dispatcher = dispatcher { error("Companion resolved the package service") }
        val result = query(dispatcher, listOf(PRESENT_PACKAGE), callerUid = COMPANION_UID) as Frame.Failure
        assertEquals(ErrorCode.PERMISSION_DENIED, result.error.code)
    }

    private fun dispatcher(mainPackages: () -> PackageVersionLookup?): DaemonCallDispatcher {
        val handlers = Handlers { _, failure -> throw failure }
        PackageVersionHandlers(mainPackages).register(handlers)
        return DaemonCallDispatcher(
            handlers = handlers,
            fileHandlers = FileHandlers(),
            session = { TestCaller(PRIMARY_UID) },
            companionSession = { TestCaller(COMPANION_UID) },
            firstSession = Job().apply { complete() },
        ) { error("a package version query took the exclusive gate") }
    }

    private suspend fun query(
        dispatcher: DaemonCallDispatcher,
        names: List<String>,
        callerUid: Int = PRIMARY_UID,
    ): Frame = dispatcher.dispatch(
        callerUid = callerUid,
        method = Methods.PackageVersions.name,
        paramsJson = encodeJson(Methods.PackageVersions.params, PackageVersionsParams(names)).toString(),
        files = emptyList(),
        requiresFile = false,
    )

    private data class TestCaller(override val appUid: Int) : DaemonCaller

    private companion object {
        const val PRIMARY_UID = 1_010_101
        const val COMPANION_UID = 10_100
        const val PRESENT_PACKAGE = "com.example.present"
        const val ABSENT_PACKAGE = "com.example.absent"
    }
}
