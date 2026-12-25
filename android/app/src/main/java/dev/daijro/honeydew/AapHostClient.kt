package dev.daijro.honeydew

import android.content.Context
import android.os.Build
import org.androidaudioplugin.PluginServiceInformation
import org.androidaudioplugin.hosting.AudioPluginClientBase
import org.androidaudioplugin.hosting.AudioPluginHostHelper
import org.androidaudioplugin.hosting.InstanceState
import org.androidaudioplugin.hosting.NativeRemotePluginInstance

/**
 * Owns official AAP service connections and remote plugin instances.
 *
 * This is deliberately a control-plane adapter: discovery, Binder connection, instantiation and
 * lifecycle are handled here. Audio buffers must be processed by the native AAP client path, not
 * by calling NativeRemotePluginInstance.process() from Honeydew's CPAL callback.
 */
class AapHostClient private constructor(context: Context) :
    AudioPluginClientBase(context.applicationContext), AutoCloseable {

    private val appContext = context.applicationContext
    private val instances = LinkedHashSet<NativeRemotePluginInstance>()

    fun queryServices(): List<PluginServiceInformation> {
        ensureSupported()
        return AudioPluginHostHelper.queryAudioPluginServices(appContext).toList()
    }

    /**
     * Connects the exact service and instantiates one plugin from it.
     * The caller owns playback preparation/activation and must later close this client.
     */
    suspend fun instantiate(
        packageName: String,
        serviceClassName: String,
        pluginId: String
    ): NativeRemotePluginInstance {
        ensureSupported()
        val service = queryServices().firstOrNull {
            it.packageName == packageName &&
                it.className == serviceClassName &&
                it.plugins.any { plugin -> plugin.pluginId == pluginId }
        } ?: throw IllegalArgumentException(
            "AAP plugin is no longer installed or its metadata changed: $packageName/$pluginId"
        )

        serviceConnector.bindAudioPluginService(service)
        val instance = native.createInstanceFromExistingConnection(pluginId)
        synchronized(instances) { instances.add(instance) }
        return instance
    }

    override fun onDispose() {
        val active = synchronized(instances) { instances.toList().also { instances.clear() } }
        active.forEach { instance ->
            runCatching {
                if (instance.state == InstanceState.ACTIVE) instance.deactivate()
                instance.destroy()
            }
        }
    }

    override fun close() {
        dispose()
    }

    private fun ensureSupported() {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "AAP hosting requires Android 10 (API 29) or later"
        }
    }

    companion object {
        /**
         * The SDK loads libandroidaudioplugin, which depends on Android's NDK Binder API.
         * Check the platform before constructing AudioPluginClientBase, whose initializer loads it.
         */
        @JvmStatic
        fun create(context: Context): AapHostClient {
            check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                "AAP hosting requires Android 10 (API 29) or later"
            }
            return AapHostClient(context)
        }
    }
}
