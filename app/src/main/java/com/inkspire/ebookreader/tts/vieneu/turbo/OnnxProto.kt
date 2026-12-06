package com.inkspire.ebookreader.tts.vieneu.turbo

import java.io.ByteArrayOutputStream

/**
 * Just enough of the ONNX protobuf format to write a small graph in memory for ONNX Runtime to load: nodes with integer
 * attributes, raw initializers, and inputs and outputs of fixed shape. Field numbers are those of `onnx.proto3`.
 */
internal object OnnxProto {
    const val FLOAT = 1
    const val UINT8 = 2
    const val INT8 = 3

    /** A tensor stored in the graph: [raw] holds its values little-endian. */
    class Initializer(val name: String, val type: Int, val dims: LongArray, val raw: ByteArray)

    class Node(val op: String, val inputs: List<String>, val outputs: List<String>, val intAttributes: Map<String, Long> = emptyMap())

    class Value(val name: String, val type: Int, val dims: LongArray)

    /** A complete `ModelProto` at IR version 8, opset 17. */
    fun model(nodes: List<Node>, initializers: List<Initializer>, inputs: List<Value>, outputs: List<Value>): ByteArray =
        message {
            varint(1, 8) // ir_version
            bytes(8, message { varint(2, 17) }) // opset_import: default domain, version 17
            bytes(7, message { // graph
                for (n in nodes) bytes(1, node(n))
                string(2, "graph")
                for (i in initializers) bytes(5, initializer(i))
                for (v in inputs) bytes(11, value(v))
                for (v in outputs) bytes(12, value(v))
            })
        }

    private fun node(n: Node) = message {
        for (i in n.inputs) string(1, i)
        for (o in n.outputs) string(2, o)
        string(4, n.op)
        for ((name, value) in n.intAttributes) bytes(5, message {
            string(1, name)
            varint(3, value)
            varint(20, 2) // AttributeType.INT
        })
    }

    private fun initializer(i: Initializer) = message {
        for (d in i.dims) varint(1, d)
        varint(2, i.type.toLong())
        string(8, i.name)
        bytes(9, i.raw)
    }

    private fun value(v: Value) = message {
        string(1, v.name)
        bytes(2, message { // TypeProto
            bytes(1, message { // TypeProto.Tensor
                varint(1, v.type.toLong())
                bytes(2, message { for (d in v.dims) bytes(1, message { varint(1, d) }) })
            })
        })
    }

    private inline fun message(build: Writer.() -> Unit): ByteArray = Writer().apply(build).out.toByteArray()

    private class Writer {
        val out = ByteArrayOutputStream()

        fun varint(field: Int, value: Long) {
            tag(field, 0)
            raw(value)
        }

        fun string(field: Int, value: String) = bytes(field, value.toByteArray(Charsets.UTF_8))

        fun bytes(field: Int, value: ByteArray) {
            tag(field, 2)
            raw(value.size.toLong())
            out.write(value)
        }

        private fun tag(field: Int, wireType: Int) = raw((field.toLong() shl 3) or wireType.toLong())

        private fun raw(value: Long) {
            var v = value
            while (v and 0x7FL.inv() != 0L) {
                out.write(((v and 0x7F) or 0x80).toInt())
                v = v ushr 7
            }
            out.write(v.toInt())
        }
    }
}
