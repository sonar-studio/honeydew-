package dev.daijro.honeydew

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.androidaudioplugin.hosting.NativeRemotePluginInstance

/** One mono float audio port and its preallocated direct transfer buffer. */
class AapAudioPortBuffer internal constructor(
    val portIndex: Int,
    val data: ByteBuffer
)

/**
 * Direct audio-port buffers for one prepared AAP instance.
 *
 * AAP represents each audio channel as an independent float port. These buffers are allocated
 * off the audio thread and reused for every block. They are intentionally not thread-safe:
 * one dedicated AAP processing worker owns them at a time.
 */
class AapAudioPortBuffers internal constructor(
    internal val owner: NativeRemotePluginInstance,
    val preparedFrameCount: Int,
    internal val generation: Long,
    val inputs: List<AapAudioPortBuffer>,
    val outputs: List<AapAudioPortBuffer>
) {
    companion object {
        internal fun allocate(
            portIndex: Int,
            byteCount: Int
        ) = AapAudioPortBuffer(
            portIndex,
            ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder())
        )
    }
}
