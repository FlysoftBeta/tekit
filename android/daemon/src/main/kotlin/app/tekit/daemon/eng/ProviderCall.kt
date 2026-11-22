package app.tekit.daemon.eng

import android.content.IContentProvider
import android.os.Build
import android.os.Bundle
import app.tekit.daemon.common.DaemonEnv
import app.tekit.protocol.Endpoints

/**
 * Android 9 uses the four-argument string variant of IContentProvider.call; some later versions
 * added authority, and Android 12 uses AttributionSource. Keep the newer type out of the class
 * that Android 9 loads.
 */
internal object ProviderCall {
    fun attach(provider: IContentProvider, callingPackage: String, authority: String, extras: Bundle) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            attachWithAttributionSource(provider, callingPackage, authority, extras)
        } else {
            try {
                provider.call(callingPackage, authority, Endpoints.BRIDGE_METHOD_ATTACH, null, extras)
            } catch (_: NoSuchMethodError) {
                provider.call(callingPackage, Endpoints.BRIDGE_METHOD_ATTACH, null, extras)
            }
        }
    }

    private fun attachWithAttributionSource(
        provider: IContentProvider,
        callingPackage: String,
        authority: String,
        extras: Bundle,
    ) {
        val builderClass = Class.forName("android.content.AttributionSource\$Builder")
        val builder = builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(DaemonEnv.uid)
        builderClass.getMethod("setPackageName", String::class.java).invoke(builder, callingPackage)
        val source = builderClass.getMethod("build").invoke(builder)
        val call = provider.javaClass.methods.firstOrNull { method ->
            method.name == "call" &&
                method.parameterTypes.size == 5 &&
                method.parameterTypes[0].name == "android.content.AttributionSource"
        } ?: throw IllegalStateException("IContentProvider.call(AttributionSource,...) is unavailable")
        call.invoke(provider, source, authority, Endpoints.BRIDGE_METHOD_ATTACH, null, extras)
    }
}
