package com.pixl.manager.util

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer as JByteBuffer
import java.nio.ByteOrder

/**
 * 字节缓冲区 - 移植自 protocol.js 的 ByteBuffer
 * 用于 BLE 协议数据的读写
 */
class ByteBuffer {
    private var buffer: ByteArrayOutputStream
    private var readBuffer: ByteArray? = null
    private var readOffset: Int = 0
    private var writeOffset: Int = 0
    private var isReading: Boolean = false

    constructor() {
        buffer = ByteArrayOutputStream(1024)
    }

    constructor(data: ByteArray) {
        buffer = ByteArrayOutputStream(data.size)
        buffer.write(data, 0, data.size)
        readBuffer = data
        writeOffset = data.size
    }

    companion object {
        fun wrap(data: ByteArray): ByteBuffer {
            return ByteBuffer(data)
        }
    }

    // ============ 读取方法 ============

    private fun ensureReadMode() {
        if (!isReading) {
            isReading = true
            readBuffer = buffer.toByteArray()
            readOffset = 0
        }
    }

    fun readUint8(): Int {
        ensureReadMode()
        val buf = readBuffer ?: return 0
        if (readOffset >= buf.size) return 0
        return buf[readOffset++].toInt() and 0xFF
    }

    fun readUint16(): Int {
        ensureReadMode()
        val buf = readBuffer ?: return 0
        if (readOffset + 2 > buf.size) return 0
        val value = (buf[readOffset].toInt() and 0xFF) or
                ((buf[readOffset + 1].toInt() and 0xFF) shl 8)
        readOffset += 2
        return value
    }

    fun readUint32(): Long {
        ensureReadMode()
        val buf = readBuffer ?: return 0
        if (readOffset + 4 > buf.size) return 0
        val value = (buf[readOffset].toLong() and 0xFF) or
                ((buf[readOffset + 1].toLong() and 0xFF) shl 8) or
                ((buf[readOffset + 2].toLong() and 0xFF) shl 16) or
                ((buf[readOffset + 3].toLong() and 0xFF) shl 24)
        readOffset += 4
        return value
    }

    fun readBytes(length: Int): ByteArray {
        ensureReadMode()
        val buf = readBuffer ?: return ByteArray(0)
        val actualLen = minOf(length, buf.size - readOffset)
        if (actualLen <= 0) return ByteArray(0)
        val bytes = ByteArray(actualLen)
        System.arraycopy(buf, readOffset, bytes, 0, actualLen)
        readOffset += actualLen
        return bytes
    }

    fun remaining(): Int {
        if (!isReading) {
            return buffer.size()
        }
        val buf = readBuffer ?: return 0
        return buf.size - readOffset
    }

    // ============ 写入方法 ============

    private fun ensureWriteMode() {
        if (isReading) {
            throw IllegalStateException("Cannot write while in reading mode")
        }
    }

    fun writeUint8(value: Int) {
        ensureWriteMode()
        buffer.write(value and 0xFF)
        writeOffset += 1
    }

    fun writeUint16(value: Int) {
        ensureWriteMode()
        buffer.write(value and 0xFF)
        buffer.write((value shr 8) and 0xFF)
        writeOffset += 2
    }

    fun writeUint32(value: Long) {
        ensureWriteMode()
        buffer.write((value and 0xFF).toInt())
        buffer.write(((value shr 8) and 0xFF).toInt())
        buffer.write(((value shr 16) and 0xFF).toInt())
        buffer.write(((value shr 24) and 0xFF).toInt())
        writeOffset += 4
    }

    fun writeByte(value: Int) {
        writeUint8(value)
    }

    fun writeBytes(bytes: ByteArray) {
        ensureWriteMode()
        buffer.write(bytes, 0, bytes.size)
        writeOffset += bytes.size
    }

    fun writeBytes(byteBuffer: ByteBuffer) {
        writeBytes(byteBuffer.toByteArray())
    }

    // ============ 结果获取 ============

    fun toByteArray(): ByteArray {
        return if (isReading) {
            val buf = readBuffer ?: ByteArray(0)
            buf.copyOf(buf.size)
        } else {
            buffer.toByteArray()
        }
    }

    fun getWriteOffset(): Int = writeOffset

    fun flip(): ByteBuffer {
        readBuffer = buffer.toByteArray()
        readOffset = 0
        isReading = true
        return this
    }
}

// ============ UTF-8 编解码 ============

fun encodeUTF8(str: String): ByteArray {
    return str.toByteArray(Charsets.UTF_8)
}

fun decodeUTF8(bytes: ByteArray): String {
    return String(bytes, Charsets.UTF_8)
}

// ============ 字符串读写扩展 ============

fun readString(bb: ByteBuffer): String {
    val size = bb.readUint16()
    val bytes = bb.readBytes(size)
    return decodeUTF8(bytes)
}

fun writeString(bb: ByteBuffer, str: String) {
    val bytes = encodeUTF8(str)
    bb.writeUint16(bytes.size)
    bb.writeBytes(bytes)
}
