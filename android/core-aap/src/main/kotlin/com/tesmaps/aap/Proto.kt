package com.tesmaps.aap

import java.io.ByteArrayOutputStream

/** Exact encoded byte length of an unsigned 64-bit protobuf varint (1..10). */
internal fun varintSize(value: Long): Int =
    if (value == 0L) 1 else (70 - value.countLeadingZeroBits()) / 7

/** Writes an unsigned 64-bit protobuf varint into [buf] at [offset] and returns the next offset. */
internal fun writeVarint(buf: ByteArray, offset: Int, value: Long): Int {
    var pos = offset
    var rest = value
    while ((rest and 0x7FL.inv()) != 0L) {
        buf[pos++] = ((rest and 0x7FL) or 0x80L).toByte()
        rest = rest ushr 7
    }
    buf[pos++] = rest.toByte()
    return pos
}

/** The small part of protobuf that the AAP messages need. */
internal class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun int(field: Int, value: Long) = apply {
        varint((field shl 3).toLong())
        varint(value)
    }

    fun int(field: Int, value: Int) = int(field, value.toLong())
    fun bool(field: Int, value: Boolean) = int(field, if (value) 1 else 0)
    fun string(field: Int, value: String) = bytes(field, value.toByteArray())
    fun message(field: Int, build: ProtoWriter.() -> Unit) = bytes(field, proto(build))

    fun bytes(field: Int, value: ByteArray) = apply {
        varint(((field shl 3) or 2).toLong())
        varint(value.size.toLong())
        out.write(value)
    }

    private fun varint(value: Long) {
        var rest = value
        while (rest and 0x7FL.inv() != 0L) {
            out.write(((rest and 0x7F) or 0x80).toInt())
            rest = rest ushr 7
        }
        out.write(rest.toInt())
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}

internal fun proto(build: ProtoWriter.() -> Unit): ByteArray = ProtoWriter().apply(build).toByteArray()

internal class ProtoField(val number: Int, val value: Long, val bytes: ByteArray?)

internal class ProtoMessage(private val fields: List<ProtoField>) {
    fun long(number: Int): Long? = fields.lastOrNull { it.number == number && it.bytes == null }?.value
    fun int(number: Int): Int? = long(number)?.toInt()
    fun message(number: Int): ProtoMessage? = messages(number).lastOrNull()
    fun messages(number: Int): List<ProtoMessage> =
        fields.filter { it.number == number }.mapNotNull { f -> f.bytes?.let(::parse) }

    companion object {
        fun parse(data: ByteArray): ProtoMessage = parse(data, 0, data.size)

        fun parse(data: ByteArray, offset: Int, length: Int): ProtoMessage {
            val end = offset + length
            require(offset >= 0 && length >= 0 && end <= data.size) { "invalid slice" }
            val fields = ArrayList<ProtoField>()
            var at = offset
            fun varint(): Long {
                var result = 0L
                var shift = 0
                while (true) {
                    require(at < end && shift < 64) { "bad varint" }
                    val b = data[at++].toInt()
                    result = result or ((b and 0x7F).toLong() shl shift)
                    if (b and 0x80 == 0) return result
                    shift += 7
                }
            }
            while (at < end) {
                val tag = varint()
                val number = (tag ushr 3).toInt()
                val size = when ((tag and 7).toInt()) {
                    0 -> {
                        fields.add(ProtoField(number, varint(), null))
                        continue
                    }
                    1 -> 8L
                    2 -> varint()
                    5 -> 4L
                    else -> throw IllegalArgumentException("bad wire type")
                }
                require(size in 0..(end - at).toLong()) { "truncated field" }
                fields.add(ProtoField(number, 0L, data.copyOfRange(at, at + size.toInt())))
                at += size.toInt()
            }
            return ProtoMessage(fields)
        }
    }
}
