package com.inkspire.ebookreader.tts.vieneu.turbo

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel

/**
 * The float arrays of a NumPy `.npz` archive saved uncompressed (`numpy.savez`), memory-mapped where they lie in the file,
 * so a 50 MB array costs no copy and no heap. Only little-endian float32 arrays in C order are read; anything else, or a
 * compressed entry, is refused, because the file is pinned and a different layout means the wrong file.
 */
class NpzArchive(file: File) {
    /** One array: its shape, and its values in C order. */
    class Array(val shape: IntArray, val values: FloatBuffer)

    private val arrays: Map<String, Array>

    init {
        val mapped = RandomAccessFile(file, "r").use { raf ->
            raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, raf.length()).order(ByteOrder.LITTLE_ENDIAN)
        }
        arrays = buildMap {
            var offset = 0
            while (offset + LOCAL_HEADER <= mapped.limit() && mapped.getInt(offset) == LOCAL_SIGNATURE) {
                val flags = mapped.getShort(offset + 6).toInt()
                val method = mapped.getShort(offset + 8).toInt()
                var size = mapped.getInt(offset + 18).toLong() and 0xFFFFFFFFL
                val nameLength = mapped.getShort(offset + 26).toInt() and 0xFFFF
                val extraLength = mapped.getShort(offset + 28).toInt() and 0xFFFF
                val name = String(ByteArray(nameLength) { mapped.get(offset + LOCAL_HEADER + it) }, Charsets.UTF_8)
                val extraStart = offset + LOCAL_HEADER + nameLength
                if (size == 0xFFFFFFFFL) size = zip64Size(mapped, extraStart, extraLength)
                if (method != STORED || flags and DATA_DESCRIPTOR != 0) throw IOException("$name is not stored plainly in ${file.name}")
                val data = extraStart + extraLength
                put(name.removeSuffix(".npy"), readNpy(mapped, data, name))
                offset = data + size.toInt()
            }
        }
    }

    /** The array saved as [name], or an error naming the archive's contents. */
    operator fun get(name: String): Array = arrays[name] ?: throw IOException("no $name in archive, only ${arrays.keys}")

    private fun zip64Size(buffer: ByteBuffer, start: Int, length: Int): Long {
        var at = start
        while (at + 4 <= start + length) {
            val id = buffer.getShort(at).toInt() and 0xFFFF
            val size = buffer.getShort(at + 2).toInt() and 0xFFFF
            // The zip64 field holds the uncompressed size first, then the compressed one; stored, they are equal.
            if (id == ZIP64_EXTRA) return buffer.getLong(at + 4)
            at += 4 + size
        }
        throw IOException("missing zip64 size")
    }

    /** The `.npy` at [start]: a magic string, a version, a header dictionary, then the raw values. */
    private fun readNpy(buffer: ByteBuffer, start: Int, name: String): Array {
        if (buffer.get(start) != 0x93.toByte() || buffer.get(start + 1) != 'N'.code.toByte()) throw IOException("$name is not .npy")
        val major = buffer.get(start + 6).toInt()
        val (headerLength, headerStart) = if (major == 1) {
            (buffer.getShort(start + 8).toInt() and 0xFFFF) to start + 10
        } else {
            buffer.getInt(start + 8) to start + 12
        }
        val header = String(ByteArray(headerLength) { buffer.get(headerStart + it) }, Charsets.ISO_8859_1)
        if ("'<f4'" !in header || "'fortran_order': False" !in header) throw IOException("$name is not little-endian float32 in C order: $header")
        val shape = SHAPE.find(header)?.groupValues?.get(1)
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.map { it.toInt() }?.toIntArray()
            ?: throw IOException("$name has no shape: $header")
        val count = shape.fold(1) { a, b -> a * b }
        val values = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        values.position(headerStart + headerLength)
        values.limit(headerStart + headerLength + count * 4)
        return Array(shape, values.slice().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer())
    }

    private companion object {
        const val LOCAL_SIGNATURE = 0x04034b50
        const val LOCAL_HEADER = 30
        const val STORED = 0
        const val DATA_DESCRIPTOR = 0x8
        const val ZIP64_EXTRA = 0x0001
        val SHAPE = Regex("'shape':\\s*\\(([^)]*)\\)")
    }
}
