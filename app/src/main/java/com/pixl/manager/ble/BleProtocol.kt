package com.pixl.manager.ble

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.pixl.manager.model.*
import com.pixl.manager.util.*
import com.pixl.manager.util.EventBus
import com.pixl.manager.util.EventBusSingleton
import java.io.ByteArrayOutputStream

/**
 * BLE 通信协议 - 移植自 protocol.js
 * 完全复刻 Pixl.js BLE 协议逻辑
 */
class BleProtocol {

    companion object {
        private const val TAG = "BleProtocol"
        const val MTU_SIZE = 250
        const val MTU_MAX_DATA_SIZE = 247
        const val DF_HEADER_SIZE = 4
        const val DF_MAX_DATA_SIZE = MTU_MAX_DATA_SIZE - DF_HEADER_SIZE
    }

    private var bleManager: BleManager? = null
    private val handler = Handler(Looper.getMainLooper())
    private var opTimeoutRunnable: Runnable? = null
    private val OP_TIMEOUT_MS = 5000L  // 5秒超时

    // EventBus 监听器引用，用于销毁时移除
    private var rxListener: EventBus.Listener? = null
    private var disconnectListener: EventBus.Listener? = null

    // 操作队列
    private data class OpItem(
        val cmd: Int,
        val txDataCb: (ByteBuffer) -> Unit,
        val rxDataCb: (ByteBuffer) -> Any?,
        val onComplete: (ResultPacket) -> Unit,
        val onError: (Exception) -> Unit
    )

    data class ResultPacket(val cmd: Int, val status: Int, val data: Any?)

    private val opQueue = mutableListOf<OpItem>()
    private var opOngoing = false
    private var currentResolve: ((ByteArray) -> Unit)? = null
    private var currentReject: ((Exception) -> Unit)? = null

    // 分片接收状态
    private var rxDataView: ByteBuffer? = null
    private var rxChunkState = "NONE" // NONE / CHUNK

    // 文件写入队列
    private data class WriteItem(
        val path: String,
        val fileData: ByteArray,
        val progressCb: ((Long, Long) -> Unit)?,
        val successCb: () -> Unit,
        val errorCb: (Exception) -> Unit
    )
    private val fileWriteQueue = mutableListOf<WriteItem>()
    private var fileWriteOngoing = false

    /**
     * 初始化协议
     */
    fun init(manager: BleManager) {
        bleManager = manager
        rxListener = EventBusSingleton.shared().addListener("ble_rx_data") { data ->
            if (data is ByteArray) {
                onRxData(data)
            }
        }
        disconnectListener = EventBusSingleton.shared().addListener("ble_disconnected") {
            onBleDisconnected()
        }
    }

    /**
     * 销毁，移除 EventBus 监听器并清理状态，防止内存泄漏
     */
    fun destroy() {
        rxListener?.let { EventBusSingleton.shared().removeListener(it) }
        rxListener = null
        disconnectListener?.let { EventBusSingleton.shared().removeListener(it) }
        disconnectListener = null
        bleManager = null
        opTimeoutRunnable?.let { handler.removeCallbacks(it) }
        opTimeoutRunnable = null
        opQueue.clear()
        opOngoing = false
        fileWriteQueue.clear()
        fileWriteOngoing = false
        currentResolve = null
        currentReject = null
        rxDataView = null
        rxChunkState = "NONE"
    }

    // ============ Header 读写 ============

    private fun readHeader(bb: ByteBuffer): Map<String, Int> {
        return mapOf(
            "cmd" to bb.readUint8(),
            "status" to bb.readUint8(),
            "chunk" to bb.readUint16()
        )
    }

    // ============ Meta 读写 ============

    private fun readMeta(bb: ByteBuffer): FileMeta {
        val size = bb.readUint8()
        val meta = FileMeta()
        if (size == 0) return meta

        val metaBytes = bb.readBytes(size)
        val mb = ByteBuffer.wrap(metaBytes)
        while (mb.remaining() > 0) {
            val type = mb.readUint8()
            when (type) {
                1 -> { // notes
                    val typeSize = mb.readUint8()
                    if (typeSize > 0) {
                        val bytes = mb.readBytes(typeSize)
                        meta.notes = decodeUTF8(bytes)
                    }
                }
                2 -> { // flags
                    val flags = mb.readUint8()
                    meta.flags.hide = (flags and 1) != 0
                    meta.flags.readonly = (flags and 4) != 0
                }
                3 -> { // amiibo
                    meta.amiibo.head = mb.readUint32()
                    meta.amiibo.tail = mb.readUint32()
                }
            }
        }
        return meta
    }

    private fun writeMeta(bb: ByteBuffer, meta: FileMeta) {
        val notesBytes = encodeUTF8(meta.notes)
        if (notesBytes.size > 90) throw Exception("备注最大只能是90字节")

        val tb = ByteBuffer()
        if (meta.notes.isNotEmpty()) {
            tb.writeUint8(1)
            tb.writeUint8(notesBytes.size)
            tb.writeBytes(notesBytes)
        }
        tb.writeUint8(2)
        var flags = 0
        if (meta.flags.hide) flags = flags or 1
        if (meta.flags.readonly) flags = flags or 4
        tb.writeUint8(flags)
        if (meta.amiibo.head > 0 || meta.amiibo.tail > 0) {
            tb.writeUint8(3)
            tb.writeUint32(meta.amiibo.head)
            tb.writeUint32(meta.amiibo.tail)
        }
        tb.flip()
        bb.writeUint8(tb.getWriteOffset())
        bb.writeBytes(tb)
    }

    // ============ 帧发送 ============

    private fun txDataFrame(cmd: Int, status: Int, chunk: Int, data: ByteArray?) {
        val bb = ByteBuffer()
        bb.writeUint8(cmd)
        bb.writeUint8(status)
        bb.writeUint16(chunk)
        if (data != null) {
            bb.writeBytes(data)
        }
        val frameData = bb.toByteArray()
        Log.d(TAG, "txDataFrame: cmd=0x${cmd.toString(16)}, frameSize=${frameData.size}")
        bleManager?.txData(frameData)
    }

    // ============ 接收数据处理 ============

    private fun onRxData(data: ByteArray) {
        Log.d(TAG, "onRxData: dataSize=${data.size}, chunkState=$rxChunkState")
        val buff = ByteBuffer.wrap(data)
        val h = readHeader(buff)
        val chunkVal = h["chunk"]!!
        Log.d(TAG, "onRxData: cmd=0x${h["cmd"]!!.toString(16)}, status=${h["status"]}, chunk=0x${chunkVal.toString(16)}")

        if ((chunkVal and 0x8000) != 0) {
            // 分片开始/中间
            if (rxChunkState == "NONE") {
                rxDataView = ByteBuffer.wrap(data)
                rxChunkState = "CHUNK"
                Log.d(TAG, "分片开始")
            } else if (rxChunkState == "CHUNK") {
                val remaining = buff.remaining()
                val bytes = buff.readBytes(remaining)
                rxDataView?.writeBytes(bytes)
                Log.d(TAG, "分片中间: +${bytes.size} bytes")
            }
        } else {
            // 单包或最后一包
            var cbData = data
            if (rxChunkState == "CHUNK") {
                val remaining = buff.remaining()
                val bytes = buff.readBytes(remaining)
                rxDataView?.writeBytes(bytes)
                rxDataView?.flip()
                cbData = rxDataView?.toByteArray() ?: ByteArray(0)
                Log.d(TAG, "分片结束: totalSize=${cbData.size}")
            }
            val resolve = currentResolve
            currentResolve = null
            rxChunkState = "NONE"
            rxDataView = null
            if (resolve != null) {
                Log.d(TAG, "通过 handler 切换到主线程调用 currentResolve, dataSize=${cbData.size}")
                // 切换到主线程执行回调，确保与超时机制线程一致
                handler.post {
                    try {
                        Log.d(TAG, "开始调用 currentResolve")
                        resolve.invoke(cbData)
                        Log.d(TAG, "currentResolve 调用完成")
                    } catch (e: Exception) {
                        Log.e(TAG, "currentResolve 异常: ${e.message}", e)
                    }
                }
            } else {
                Log.w(TAG, "currentResolve 为 null，丢弃响应数据")
            }
        }
    }

    private fun onBleDisconnected() {
        Log.w(TAG, "BLE断开连接")
        opTimeoutRunnable?.let { handler.removeCallbacks(it) }
        opTimeoutRunnable = null
        rxDataView = null
        rxChunkState = "NONE"
        currentResolve = null

        // 记录断开时还挂着的操作，逐个用异常结束；
        // 否则批量上传/下载会在断线后一直等待回调，界面永远卡在“上传中”。
        val pendingReject = currentReject
        currentReject = null
        val pendingOps = opQueue.toList()
        opQueue.clear()
        opOngoing = false
        val pendingWrites = fileWriteQueue.toList()
        fileWriteQueue.clear()
        fileWriteOngoing = false

        val disconnectError = Exception("蓝牙已断开")
        pendingWrites.forEach { item ->
            runCatching { item.errorCb(disconnectError) }
                .onFailure { Log.e(TAG, "处理断线回调异常", it) }
        }
        pendingOps.forEach { item ->
            runCatching { item.onError(disconnectError) }
                .onFailure { Log.e(TAG, "处理断线回调异常", it) }
        }
        pendingReject?.let { reject ->
            runCatching { reject(disconnectError) }
                .onFailure { Log.e(TAG, "处理断线回调异常", it) }
        }
    }

    // ============ 操作队列 ============

    private fun opQueuePush(
        cmd: Int,
        txDataCb: (ByteBuffer) -> Unit,
        rxDataCb: (ByteBuffer) -> Any?,
        onComplete: (ResultPacket) -> Unit,
        onError: (Exception) -> Unit
    ) {
        opQueue.add(OpItem(cmd, txDataCb, rxDataCb, onComplete, onError))
        processOpQueue()
    }

    private fun processOpQueue() {
        if (!opOngoing && opQueue.isNotEmpty()) {
            val op = opQueue.removeAt(0)
            processOp(op)
        }
    }

    private fun processOp(op: OpItem) {
        opOngoing = true
        Log.d(TAG, "processOp: cmd=0x${op.cmd.toString(16)}")

        // 设置接收回调
        val receivePromise: (ByteArray) -> Unit = { data ->
            Log.d(TAG, "收到响应: cmd=0x${op.cmd.toString(16)}, dataSize=${data.size}")
            opTimeoutRunnable?.let { handler.removeCallbacks(it) }
            opTimeoutRunnable = null
            try {
                val resultBb = ByteBuffer.wrap(data)
                val h = readHeader(resultBb)
                val resultData = op.rxDataCb(resultBb)
                opOngoing = false
                op.onComplete(ResultPacket(h["cmd"]!!, h["status"]!!, resultData))
                processOpQueue()
            } catch (e: Exception) {
                Log.e(TAG, "processOp 解析响应异常: ${e.message}")
                opOngoing = false
                op.onError(e)
                processOpQueue()
            }
        }
        currentResolve = receivePromise
        currentReject = { e ->
            opTimeoutRunnable?.let { handler.removeCallbacks(it) }
            opTimeoutRunnable = null
            opOngoing = false
            op.onError(e)
            processOpQueue()
        }

        // 设置超时
        opTimeoutRunnable = Runnable {
            if (opOngoing) {
                Log.e(TAG, "操作超时: cmd=0x${op.cmd.toString(16)}")
                opOngoing = false
                currentResolve = null
                op.onError(Exception("操作超时"))
                processOpQueue()
            }
        }
        handler.postDelayed(opTimeoutRunnable!!, OP_TIMEOUT_MS)

        // 发送数据
        val bb = ByteBuffer()
        op.txDataCb(bb)
        val payload = bb.toByteArray()
        Log.d(TAG, "发送命令: cmd=0x${op.cmd.toString(16)}, payloadSize=${payload.size}")
        txDataFrame(op.cmd, 0, 0, payload)
    }

    // ============ 路径校验 ============

    private fun pathValidation(path: String) {
        if (encodeUTF8(path).size > 63) {
            throw Exception("文件路径最大不能超过63个字节")
        }
        if (path.length > 3) {
            val lastSlash = path.lastIndexOf('/')
            val fileName = path.substring(lastSlash + 1)
            if (encodeUTF8(fileName).size > 47) {
                throw Exception("文件名最大不能超过47个字节")
            }
        }
    }

    // ============ 公开 API ============

    fun getVersion(onComplete: (ResultPacket) -> Unit, onError: (Exception) -> Unit) {
        opQueuePush(0x01,
            { _ -> },
            { b ->
                val ver = readString(b)
                var bleAddr = ""
                if (b.remaining() > 0) {
                    bleAddr = readString(b)
                }
                mapOf("ver" to ver, "ble_addr" to bleAddr)
            },
            onComplete, onError
        )
    }

    fun enterDfu(onComplete: (ResultPacket) -> Unit, onError: (Exception) -> Unit) {
        opQueuePush(0x02, { _ -> }, { _ -> }, onComplete, onError)
    }

    fun vfsGetDriveList(onComplete: (ResultPacket) -> Unit, onError: (Exception) -> Unit) {
        opQueuePush(0x10,
            { _ -> },
            { b ->
                val drives = mutableListOf<DriveInfo>()
                val dCnt = b.readUint8()
                for (i in 0 until dCnt) {
                    if (b.remaining() <= 0) break
                    val status = b.readUint8()
                    val label = b.readUint8().toChar().toString()
                    val name = readString(b)
                    val totalSize = b.readUint32()
                    val usedSize = b.readUint32()
                    drives.add(DriveInfo(status, label, name, totalSize, usedSize))
                }
                drives
            },
            onComplete, onError
        )
    }

    fun vfsDriveFormat(path: Char, onComplete: (ResultPacket) -> Unit, onError: (Exception) -> Unit) {
        opQueuePush(0x11,
            { b -> b.writeByte(path.code) },
            { _ -> },
            onComplete, onError
        )
    }

    fun vfsReadFolder(dir: String, onComplete: (ResultPacket) -> Unit, onError: (Exception) -> Unit) {
        opQueuePush(0x16,
            { b -> writeString(b, dir) },
            { bb ->
                val files = mutableListOf<FileInfo>()
                while (bb.remaining() > 0) {
                    val name = readString(bb)
                    val size = bb.readUint32()
                    val type = bb.readUint8()
                    val meta = readMeta(bb)
                    files.add(FileInfo(name, size, type, meta))
                }
                files
            },
            onComplete, onError
        )
    }

    fun vfsCreateFolder(dir: String, onComplete: (ResultPacket) -> Unit, onError: (Exception) -> Unit) {
        opQueuePush(0x17,
            { b ->
                pathValidation(dir)
                writeString(b, dir)
            },
            { _ -> },
            onComplete, onError
        )
    }

    fun vfsRemove(path: String, onComplete: (ResultPacket) -> Unit, onError: (Exception) -> Unit) {
        opQueuePush(0x18,
            { b -> writeString(b, path) },
            { _ -> },
            onComplete, onError
        )
    }

    fun vfsRename(oldPath: String, newPath: String, onComplete: (ResultPacket) -> Unit, onError: (Exception) -> Unit) {
        opQueuePush(0x19,
            { b ->
                pathValidation(oldPath)
                pathValidation(newPath)
                writeString(b, oldPath)
                writeString(b, newPath)
            },
            { _ -> },
            onComplete, onError
        )
    }

    fun vfsUpdateMeta(path: String, meta: FileMeta, onComplete: (ResultPacket) -> Unit, onError: (Exception) -> Unit) {
        opQueuePush(0x1a,
            { b ->
                writeString(b, path)
                writeMeta(b, meta)
            },
            { _ -> },
            onComplete, onError
        )
    }

    private fun vfsOpenFile(path: String, mode: String, onComplete: (ResultPacket) -> Unit, onError: (Exception) -> Unit) {
        opQueuePush(0x12,
            { b ->
                pathValidation(path)
                writeString(b, path)
                if (mode == "r") {
                    b.writeUint8(0x08)
                } else {
                    b.writeUint8(0x16)
                }
            },
            { b -> mapOf("file_id" to b.readUint8()) },
            onComplete, onError
        )
    }

    private fun vfsCloseFile(fileId: Int, onComplete: (ResultPacket) -> Unit, onError: (Exception) -> Unit) {
        opQueuePush(0x13,
            { b -> b.writeUint8(fileId) },
            { _ -> },
            onComplete, onError
        )
    }

    private fun vfsReadFile(fileId: Int, onComplete: (ResultPacket) -> Unit, onError: (Exception) -> Unit) {
        opQueuePush(0x14,
            { b -> b.writeUint8(fileId) },
            { b ->
                val remaining = b.remaining()
                if (remaining <= 0) ByteArray(0) else b.readBytes(remaining)
            },
            onComplete, onError
        )
    }

    private fun vfsWriteFile(fileId: Int, data: ByteArray, onComplete: (ResultPacket) -> Unit, onError: (Exception) -> Unit) {
        opQueuePush(0x15,
            { b ->
                b.writeUint8(fileId)
                b.writeBytes(data)
            },
            { _ -> },
            onComplete, onError
        )
    }

    // ============ 文件读写辅助函数 ============

    fun vfsHelperReadFile(
        path: String,
        successCb: (ByteArray) -> Unit,
        errorCb: (Exception) -> Unit
    ) {
        Log.i(TAG, "vfsHelperReadFile: path=$path")
        vfsOpenFile(path, "r", { res ->
            if (res.status != 0) {
                Log.e(TAG, "打开文件失败: status=${res.status}")
                errorCb(Exception("打开文件失败: status=${res.status}"))
                return@vfsOpenFile
            }
            @Suppress("UNCHECKED_CAST")
            val fileId = (res.data as Map<String, Int>)["file_id"]!!
            Log.d(TAG, "文件打开成功, fileId=$fileId")
            val chunks = mutableListOf<ByteArray>()

            fun readNext() {
                vfsReadFile(fileId, { readRes ->
                    val data = readRes.data as ByteArray
                    if (data.isNotEmpty()) {
                        chunks.add(data)
                        Log.d(TAG, "读取分片: size=${data.size}, total=${chunks.sumOf { it.size }}")
                        if (data.size < DF_MAX_DATA_SIZE) {
                            // 读取完毕，合并
                            val result = mergeChunks(chunks)
                            Log.i(TAG, "文件读取完成: totalSize=${result.size}")
                            vfsCloseFile(fileId, { successCb(result) }, { successCb(result) })
                        } else {
                            readNext()
                        }
                    } else {
                        val result = mergeChunks(chunks)
                        Log.i(TAG, "文件读取完成: totalSize=${result.size}")
                        vfsCloseFile(fileId, { successCb(result) }, { successCb(result) })
                    }
                }, { e ->
                    vfsCloseFile(fileId, { errorCb(e) }, { errorCb(e) })
                })
            }
            readNext()
        }, errorCb)
    }

    fun vfsHelperWriteFile(
        path: String,
        fileData: ByteArray,
        progressCb: ((Long, Long) -> Unit)?,
        successCb: () -> Unit,
        errorCb: (Exception) -> Unit
    ) {
        Log.i(TAG, "vfsHelperWriteFile: path=$path, size=${fileData.size} bytes")
        fileWriteQueue.add(WriteItem(path, fileData, progressCb, successCb, errorCb))
        processFileWriteQueue()
    }

    private fun processFileWriteQueue() {
        if (!fileWriteOngoing && fileWriteQueue.isNotEmpty()) {
            val item = fileWriteQueue.removeAt(0)
            fileWriteOngoing = true
            processFileWrite(item.path, item.fileData, item.progressCb, item.successCb, item.errorCb) {
                fileWriteOngoing = false
                processFileWriteQueue()
            }
        }
    }

    private fun processFileWrite(
        path: String,
        fileData: ByteArray,
        progressCb: ((Long, Long) -> Unit)?,
        successCb: () -> Unit,
        errorCb: (Exception) -> Unit,
        doneCb: () -> Unit
    ) {
        Log.d(TAG, "processFileWrite: path=$path, fileSize=${fileData.size}")
        val buffer = ByteBuffer.wrap(fileData)
        val fileSize = fileData.size.toLong()

        vfsOpenFile(path, "w", { res ->
            if (res.status != 0) {
                Log.e(TAG, "创建文件失败: status=${res.status}")
                errorCb(Exception("创建文件失败: status=${res.status}"))
                doneCb()
                return@vfsOpenFile
            }
            @Suppress("UNCHECKED_CAST")
            val fileId = (res.data as Map<String, Int>)["file_id"]!!
            Log.d(TAG, "文件创建成功, fileId=$fileId")
            var writeOffset = 0L
            val batchSize = DF_MAX_DATA_SIZE - 1

            fun writeNext() {
                if (writeOffset < fileSize) {
                    val currentBatch = minOf(batchSize.toLong(), fileSize - writeOffset).toInt()
                    // 批量读取，避免逐字节 readUint8() 的性能损耗
                    val chunk = buffer.readBytes(currentBatch)
                    writeOffset += chunk.size

                    vfsWriteFile(fileId, chunk, {
                        progressCb?.invoke(writeOffset, fileSize)
                        Log.d(TAG, "写入进度: $writeOffset/$fileSize")
                        writeNext()
                    }, { e ->
                        Log.e(TAG, "写入失败: ${e.message}")
                        vfsCloseFile(fileId, { errorCb(e) }, { errorCb(e) })
                        doneCb()
                    })
                } else {
                    Log.i(TAG, "文件写入完成")
                    vfsCloseFile(fileId, {
                        Log.i(TAG, "文件关闭成功")
                        successCb()
                        doneCb()
                    }, { e ->
                        Log.e(TAG, "关闭文件失败: ${e.message}")
                        errorCb(e)
                        doneCb()
                    })
                }
            }
            writeNext()
        }, { e ->
            errorCb(e)
            doneCb()
        })
    }

    private fun mergeChunks(chunks: List<ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        for (chunk in chunks) {
            output.write(chunk)
        }
        return output.toByteArray()
    }

    fun appendSegment(base: String, name: String): String {
        return if (base.length >= 3 && base.substring(2) == "/") {
            base + name
        } else {
            base + "/" + name
        }
    }
}
