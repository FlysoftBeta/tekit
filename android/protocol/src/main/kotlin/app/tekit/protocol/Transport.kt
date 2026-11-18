package app.tekit.protocol

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream

/** A bidirectional, ordered stream of frames. Closing it unblocks a pending [read]. */
interface FrameTransport : Closeable {
    /** Blocks until a frame arrives; returns null on a clean end of stream. */
    fun read(): Frame?

    /** Thread-safe. */
    fun write(frame: Frame)
}

/**
 * Frames over a pair of byte streams: a socket's streams, or a child process's stdout/stdin.
 * [resource] is what [close] releases, e.g. the socket or both pipe ends.
 */
class StreamTransport(input: InputStream, output: OutputStream, private val resource: Closeable) :
    FrameTransport {
    private val input = DataInputStream(BufferedInputStream(input))
    private val output = DataOutputStream(BufferedOutputStream(output))
    private val writeLock = Any()

    override fun read(): Frame? = FrameCodec.read(input)

    override fun write(frame: Frame) {
        synchronized(writeLock) { FrameCodec.write(output, frame) }
    }

    override fun close() {
        resource.close()
    }
}
