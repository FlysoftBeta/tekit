package app.tekit.daemon.core.device

import android.content.IContentProvider
import android.os.Build
import android.os.Bundle
import app.tekit.daemon.common.DaemonEnv
import app.tekit.protocol.Endpoints

/**
 * Calls a content provider through the hidden `IContentProvider` interface. Android 9 uses the
 * five-argument variant with an explicit authority; later versions can use an AttributionSource.
 */
internal object ProviderCall {
    fun attach(provider: IContentProvider, callingPackage: String, authority: String, extras: Bundle) {
        call(provider, callingPackage, authority, Endpoints.BRIDGE_METHOD_ATTACH, null, extras)
    }

    fun call(
        provider: IContentProvider,
        callingPackage: String,
        authority: String,
        method: String,
        arg: String?,
        extras: Bundle?,
    ): Bundle? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return callWithAttributionSource(provider, callingPackage, authority, method, arg, extras)
        }
        return try {
            provider.call(callingPackage, authority, method, arg, extras)
        } catch (failure: NoSuchMethodError) {
            provider.call(callingPackage, method, arg, extras)
        }
    }

    private fun callWithAttributionSource(
        provider: IContentProvider,
        callingPackage: String,
        authority: String,
        callMethod: String,
        arg: String?,
        extras: Bundle?,
    ): Bundle? {
        val builderClass = Class.forName("android.content.AttributionSource\$Builder")
        val builder = builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(DaemonEnv.uid)
        builderClass.getMethod("setPackageName", String::class.java).invoke(builder, callingPackage)
        val source = builderClass.getMethod("build").invoke(builder)
        val call = provider.javaClass.methods.firstOrNull { candidate ->
            candidate.name == "call" &&
                candidate.parameterTypes.size == 5 &&
                candidate.parameterTypes[0].name == "android.content.AttributionSource"
        } ?: throw IllegalStateException("IContentProvider.call(AttributionSource,...) is unavailable")
        return call.invoke(provider, source, authority, callMethod, arg, extras) as Bundle?
    }
}
