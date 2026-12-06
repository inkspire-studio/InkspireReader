package com.inkspire.ebookreader.tts.vieneu.turbo

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.io.IOException

class NpzArchiveTest {
    /** `numpy.savez` of `small`, `arange(6).reshape(2, 3)` as float32, and `scalar`, a float32 0.5. */
    private val archive = NpzArchive(File(javaClass.getResource("/vieneu/tiny.npz")!!.toURI()))

    @Test
    fun `an array is read with its shape and values in C order`() {
        val small = archive["small"]
        assertArrayEquals(intArrayOf(2, 3), small.shape)
        val values = FloatArray(6).also { small.values.duplicate().get(it) }
        assertArrayEquals(floatArrayOf(0f, 1f, 2f, 3f, 4f, 5f), values, 0f)
    }

    @Test
    fun `a scalar has no dimensions and one value`() {
        val scalar = archive["scalar"]
        assertEquals(0, scalar.shape.size)
        assertEquals(0.5f, scalar.values.get(0))
    }

    @Test(expected = IOException::class)
    fun `a missing name is an error`() {
        archive["absent"]
    }
}
