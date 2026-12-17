package com.eolentislabs.eolent.files.application

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import java.io.InputStream
import java.security.MessageDigest

/**
 * The content of an upload on its way to the store: it counts and hashes what passes, and stops with 413 at the first
 * byte over the limit. The first bytes are read ahead, so they can be checked before anything is stored.
 */
public class UploadStream private constructor(
    private val source: InputStream,
    private val limit: Long,
    /** The first bytes of the content; empty for an empty file. */
    public val header: ByteArray,
) : InputStream() {
    private val hash = MessageDigest.getInstance("SHA-256")
    private var ahead = 0

    /** How many bytes passed. */
    public var count: Long = 0
        private set

    /** The SHA-256 of what passed, in lower-case hexadecimal. */
    public fun checksum(): String =
        hash
            .clone()
            .let { it as MessageDigest }
            .digest()
            .joinToString("") { "%02x".format(it) }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and BYTE
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (length == 0) return 0
        val read =
            if (ahead < header.size) {
                val n = minOf(header.size - ahead, length)
                header.copyInto(buffer, offset, ahead, ahead + n)
                ahead += n
                n
            } else {
                source.read(buffer, offset, length)
            }
        if (read < 0) return read
        count += read
        if (count > limit) throw PlatformException(PlatformErrors.PAYLOAD_TOO_LARGE)
        hash.update(buffer, offset, read)
        return read
    }

    override fun close(): Unit = source.close()

    public companion object {
        /** Reads the first [headerLength] bytes of [source] and returns the stream of the whole content. */
        public fun start(
            source: InputStream,
            limit: Long,
            headerLength: Int,
        ): UploadStream {
            val header = source.readNBytes(headerLength)
            return UploadStream(source, limit, header)
        }

        private const val BYTE = 0xFF
    }
}
