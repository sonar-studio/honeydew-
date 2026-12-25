package dev.daijro.honeydew

import android.content.Context
import android.os.Build
import org.androidaudioplugin.PluginServiceInformation
import org.androidaudioplugin.PortInformation
import org.androidaudioplugin.hosting.AudioPluginClientBase
import org.androidaudioplugin.hosting.AudioPluginHostHelper
import org.androidaudioplugin.hosting.InstanceState
import org.androidaudioplugin.hosting.NativeRemotePluginInstance
import java.nio.ByteBuffer
import java.util.IdentityHashMap

/**
 * Owns official AAP service connections and remote plugin instances.
 *
 * This is the AAP control/lifecycle adapter and worker-thread audio-port bridge. Its processing
 * methods use AAP's native client and shared-memory transport, but are not safe to call from
 * Honeydew's CPAL callback: callers must run processAudioBlock on a dedicated worker and exchange
 * audio with CPAL through a separate lock-free queue.
 */
class AapHostClient private constructor(context: Context) :
    AudioPluginClientBase(context.applicationContext), AutoCloseable {

    private val appContext = context.applicationContext
    private val instances = LinkedHashSet<NativeRemotePluginInstance>()
    private val lifecycleLock = Any()
    private data class PreparedConfig(val frameCount: Int, val generation: Long)
    private val preparedConfigs = IdentityHashMap<NativeRemotePluginInstance, PreparedConfig>()
    private var preparationGeneration = 0L

    fun queryServices(): List<PluginServiceInformation> {
        ensureSupported()
        return AudioPluginHostHelper.queryAudioPluginServices(appContext).toList()
    }

    /**
     * Bind the exact advertised service and instantiate its plugin through the official AAP
     * native client. This is a control-thread operation and may suspend while Binder connects.
     */
    suspend fun instantiate(
        packageName: String,
        serviceClassName: String,
        pluginId: String
    ): NativeRemotePluginInstance {
        ensureSupported()
        require(packageName.isNotBlank() && serviceClassName.isNotBlank() && pluginId.isNotBlank())

        val service = queryServices().firstOrNull {
            it.packageName == packageName &&
                it.className == serviceClassName &&
                it.plugins.any { plugin -> plugin.pluginId == pluginId }
        } ?: throw IllegalArgumentException(
            "AAP plugin is no longer installed or its metadata changed: $packageName/$pluginId"
        )

        synchronized(lifecycleLock) {
            check(!disposed) { "AAP host is disposed" }
        }
        serviceConnector.bindAudioPluginService(service)
        val instance = native.createInstanceFromExistingConnection(pluginId)
        synchronized(lifecycleLock) {
            if (disposed) {
                instance.destroy()
                throw IllegalStateException("AAP host was disposed while connecting")
            }
            instances.add(instance)
        }
        return instance
    }

    /** Allocate AAP shared-memory audio/event buffers for the selected block size. */
    fun prepare(
        instance: NativeRemotePluginInstance,
        frameCount: Int,
        sampleRate: Int = this.sampleRate,
        controlBytesPerBlock: Int = DEFAULT_CONTROL_BYTES_PER_BLOCK
    ) {
        require(frameCount > 0) { "frameCount must be positive" }
        require(sampleRate > 0) { "sampleRate must be positive" }
        require(controlBytesPerBlock > 0) { "controlBytesPerBlock must be positive" }
        requireOwned(instance)
        check(instance.state == InstanceState.UNPREPARED) {
            "AAP instance must be unprepared before prepare; deactivate and use the supported bus-layout reprepare flow"
        }
        instance.prepare(frameCount, sampleRate, controlBytesPerBlock)
        check(instance.state == InstanceState.INACTIVE) {
            "AAP prepare failed: instance state is ${instance.state}"
        }
        synchronized(lifecycleLock) {
            check(!disposed && instances.contains(instance)) { "AAP host was disposed during prepare" }
            preparedConfigs[instance] = PreparedConfig(frameCount, ++preparationGeneration)
        }
    }

    /**
     * Allocate direct per-port buffers after prepare and before activation.
     * Recreate them after every bus-layout change or re-prepare.
     */
    fun createAudioBuffers(instance: NativeRemotePluginInstance): AapAudioPortBuffers {
        requireOwned(instance)
        check(instance.state == InstanceState.INACTIVE) { "prepare the AAP instance before allocating audio buffers" }
        val config = synchronized(lifecycleLock) {
            preparedConfigs[instance] ?: error("AAP instance has not been prepared by this host")
        }
        val bytesPerPort = Math.multiplyExact(config.frameCount, Float.SIZE_BYTES)
        val inputs = instance.getAudioPortIndices(PortInformation.PORT_DIRECTION_INPUT).map { port ->
            AapAudioPortBuffer(port, ByteBuffer.allocateDirect(bytesPerPort))
        }
        val outputs = instance.getAudioPortIndices(PortInformation.PORT_DIRECTION_OUTPUT).map { port ->
            AapAudioPortBuffer(port, ByteBuffer.allocateDirect(bytesPerPort))
        }
        return AapAudioPortBuffers(instance, config.frameCount, config.generation, inputs, outputs)
    }

    fun activate(instance: NativeRemotePluginInstance) {
        requireOwned(instance)
        check(instance.state == InstanceState.INACTIVE) { "AAP instance is not prepared" }
        instance.activate()
        check(instance.state == InstanceState.ACTIVE) {
            "AAP activation failed: instance state is ${instance.state}"
        }
    }

    /**
     * Transfer one audio block through AAP's real audio ports.
     *
     * Fill each input buffer's direct ByteBuffer with interleaved-free mono port samples before
     * this call. After it returns, each output buffer contains that port's float samples.
     * This invokes the official AAP native process entry point and shared-memory port transfer.
     *
     * IMPORTANT: call only from a dedicated AAP worker thread, never from CPAL's realtime callback.
     */
    fun processAudioBlock(
        instance: NativeRemotePluginInstance,
        buffers: AapAudioPortBuffers,
        frameCount: Int,
        timeoutInNanoseconds: Long
    ) {
        requireOwned(instance)
        require(buffers.owner === instance) { "AAP audio buffers belong to another instance" }
        require(frameCount in 1..buffers.preparedFrameCount) { "frameCount exceeds the prepared AAP block size" }
        require(timeoutInNanoseconds >= 0) { "timeout must not be negative" }
        check(instance.state == InstanceState.ACTIVE) { "AAP instance is not active" }
        val current = synchronized(lifecycleLock) {
            preparedConfigs[instance] ?: error("AAP instance is no longer prepared")
        }
        check(current.generation == buffers.generation) {
            "AAP port layout or preparation changed; recreate the audio buffers"
        }

        val byteCount = Math.multiplyExact(frameCount, Float.SIZE_BYTES)
        buffers.inputs.forEach { port ->
            require(port.data.isDirect && port.data.capacity() >= byteCount) {
                "AAP input port ${port.portIndex} has an invalid direct buffer"
            }
            instance.setPortBuffer(port.portIndex, port.data, byteCount)
        }
        instance.process(frameCount, timeoutInNanoseconds)
        check(instance.state == InstanceState.ACTIVE) {
            "AAP processing failed: instance state is ${instance.state}"
        }
        buffers.outputs.forEach { port ->
            require(port.data.isDirect && port.data.capacity() >= byteCount) {
                "AAP output port ${port.portIndex} has an invalid direct buffer"
            }
            instance.getPortBuffer(port.portIndex, port.data, byteCount)
        }
    }

    fun process(instance: NativeRemotePluginInstance, frameCount: Int, timeoutInNanoseconds: Long) {
        requireOwned(instance)
        require(frameCount > 0) { "frameCount must be positive" }
        require(timeoutInNanoseconds >= 0) { "timeout must not be negative" }
        check(instance.state == InstanceState.ACTIVE) { "AAP instance is not active" }
        instance.process(frameCount, timeoutInNanoseconds)
        check(instance.state == InstanceState.ACTIVE) {
            "AAP processing failed: instance state is ${instance.state}"
        }
    }

    fun sendUmp(instance: NativeRemotePluginInstance, data: ByteBuffer, length: Int) {
        requireOwned(instance)
        require(data.isDirect) { "AAP UMP input must use a direct ByteBuffer" }
        require(data.position() == 0 && length in 4..data.limit() && length % 4 == 0) {
            "UMP byte length must be a positive multiple of four within a direct buffer starting at position zero"
        }
        check(instance.state == InstanceState.ACTIVE) { "AAP instance is not active" }
        instance.addEventUmpInput(data, length)
    }

    fun deactivate(instance: NativeRemotePluginInstance) {
        requireOwned(instance)
        if (instance.state == InstanceState.ACTIVE) instance.deactivate()
        check(instance.state == InstanceState.INACTIVE || instance.state == InstanceState.DESTROYED) {
            "AAP deactivation failed: instance state is ${instance.state}"
        }
    }

    /** AAP state extension payload, suitable for project persistence as an opaque byte array. */
    fun saveState(instance: NativeRemotePluginInstance): ByteArray {
        requireOwned(instance)
        check(instance.state != InstanceState.ACTIVE) { "deactivate AAP instance before saving state" }
        val size = instance.getStateSize()
        check(size >= 0) { "AAP returned an invalid state size" }
        if (size == 0) return ByteArray(0)
        return ByteArray(size).also(instance::getState)
    }

    fun restoreState(instance: NativeRemotePluginInstance, state: ByteArray) {
        requireOwned(instance)
        check(instance.state == InstanceState.UNPREPARED || instance.state == InstanceState.INACTIVE) {
            "deactivate AAP instance before restoring state"
        }
        instance.setState(state)
        check(instance.state != InstanceState.ERROR) { "AAP state restore failed" }
    }

    fun destroy(instance: NativeRemotePluginInstance) {
        synchronized(lifecycleLock) {
            if (!instances.remove(instance)) return
            preparedConfigs.remove(instance)
        }
        if (instance.state == InstanceState.ACTIVE) instance.deactivate()
        instance.destroy()
    }

    private var disposed = false

    override fun onDispose() {
        val active = synchronized(lifecycleLock) {
            disposed = true
            preparedConfigs.clear()
            instances.toList().also { instances.clear() }
        }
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

    private fun requireOwned(instance: NativeRemotePluginInstance) {
        synchronized(lifecycleLock) {
            check(!disposed) { "AAP host is disposed" }
            check(instances.contains(instance)) { "AAP instance belongs to another host" }
        }
    }

    private fun ensureSupported() {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "AAP hosting requires Android 10 (API 29) or later"
        }
    }

    companion object {
        const val DEFAULT_CONTROL_BYTES_PER_BLOCK = 8192

        /**
         * AudioPluginClientBase initializes the AAP JNI library. Check API 29 before constructing
         * it because the SDK's native library depends on Android NDK Binder.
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
