package com.pixl.manager.ble

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.pixl.manager.util.EventBusSingleton
import java.util.UUID

/**
 * BLE 蓝牙管理器 - 封装 Android BLE API
 * Nordic UART Service (NUS) 协议
 */
@SuppressLint("MissingPermission")
data class ScanDevice(val deviceId: String, val name: String, val rssi: Int)

class BleManager(private val context: Context) {

    companion object {
        private const val TAG = "BleManager"
        // NUS Service UUIDs
        val NUS_SERVICE_UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
        val NUS_CHAR_TX_UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")  // Write
        val NUS_CHAR_RX_UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")  // Notify
        private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val MTU_SIZE = 512
        private const val TX_MTU = 250
        private const val SCAN_TIMEOUT_MS = 8000L
        private const val CONNECT_TIMEOUT_MS = 6000L
    }

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter = bluetoothManager?.adapter
    private var scanner: BluetoothLeScanner? = null

    @Volatile
    private var gatt: BluetoothGatt? = null
    @Volatile
    private var txChar: BluetoothGattCharacteristic? = null
    @Volatile
    private var rxChar: BluetoothGattCharacteristic? = null

    @Volatile
    private var connected = false
    private val handler = Handler(Looper.getMainLooper())
    private var scanCallback: ScanCallback? = null
    private var isScanning = false
    private val nameCache = mutableMapOf<String, String>() // 缓存设备名称

    // 连接错误回调（在 connectToDevice 时设置）
    @Volatile
    private var connectionErrorCallback: ((Exception) -> Unit)? = null
    private var connectTimeoutRunnable: Runnable? = null

    // BLE 写入队列和回调管理
    // 注意：WriteRequest 含 ByteArray，不使用 data class 以避免 equals/hashCode 语义问题
    private class WriteRequest(
        val data: ByteArray,
        val onComplete: (() -> Unit)?,
        val onError: ((Exception) -> Unit)?
    )
    private val writeLock = Any()
    private val writeQueue = ArrayDeque<WriteRequest>()
    @Volatile
    private var isWriting = false
    @Volatile
    private var currentWriteRequest: WriteRequest? = null
    private var currentWriteOffset = 0

    /**
     * 开始扫描 BLE 设备
     * @param onDeviceFound 每发现一个新设备时回调
     * @param onComplete 扫描完成时回调，返回所有设备
     * @param onError 扫描失败时回调
     */
    fun startScan(
        onDeviceFound: (ScanDevice) -> Unit = {},
        onComplete: (List<ScanDevice>) -> Unit,
        onError: (Exception) -> Unit
    ) {
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            Log.e(TAG, "蓝牙未开启")
            onError(Exception("蓝牙未开启"))
            return
        }

        // Android 12+ 声明了 neverForLocation，无需位置服务；Android 11 及以下需要
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            if (lm != null) {
                val locEnabled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    lm.isLocationEnabled
                } else {
                    lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
                }
                if (!locEnabled) {
                    Log.e(TAG, "位置服务未开启")
                    onError(Exception("位置服务未开启，BLE扫描需要位置权限"))
                    return
                }
            }
        }

        // 先停止之前的扫描
        stopScan()

        scanner = bluetoothAdapter.bluetoothLeScanner
        if (scanner == null) {
            onError(Exception("无法获取 BLE 扫描器"))
            return
        }

        val devices = mutableListOf<ScanDevice>()
        val seenIds = mutableSetOf<String>()

        val settings = android.bluetooth.le.ScanSettings.Builder()
            .setScanMode(android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        // 不限制 Service UUID，扫描所有 BLE 设备
        val filters = emptyList<android.bluetooth.le.ScanFilter>()

        isScanning = true

        // 扫描超时
        handler.postDelayed({
            if (isScanning) {
                stopScan()
                Log.i(TAG, "扫描超时，找到 ${devices.size} 个设备")
                onComplete(devices)
            }
        }, SCAN_TIMEOUT_MS)

        try {
            scanCallback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    if (!isScanning) return
                    try {
                        val id = result.device.address
                        val name = getDeviceName(result)
                        // 过滤掉 Unknown 设备
                        if (name == "Unknown") return
                        if (seenIds.contains(id)) {
                            val existing = devices.find { it.deviceId == id }
                            if (existing != null) {
                                val idx = devices.indexOf(existing)
                                devices[idx] = ScanDevice(id, name, result.rssi)
                            }
                            return
                        }
                        seenIds.add(id)
                        val device = ScanDevice(id, name, result.rssi)
                        devices.add(device)
                        Log.i(TAG, "找到设备: $id $name 信号: ${result.rssi}")
                        // 在主线程中调用回调
                        handler.post {
                            try {
                                onDeviceFound(device)
                            } catch (e: Exception) {
                                Log.e(TAG, "onDeviceFound 异常: ${e.message}", e)
                            }
                        }
                    } catch (e: SecurityException) {
                        Log.e(TAG, "onScanResult 权限不足: ${e.message}")
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    val msg = when (errorCode) {
                        SCAN_FAILED_ALREADY_STARTED -> "已在扫描中"
                        SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "应用注册失败"
                        SCAN_FAILED_INTERNAL_ERROR -> "内部错误"
                        SCAN_FAILED_FEATURE_UNSUPPORTED -> "特性不支持"
                        else -> "未知错误($errorCode)"
                    }
                    Log.e(TAG, "扫描失败: $msg (code=$errorCode)")
                    isScanning = false
                    onError(Exception("扫描失败: $msg"))
                }
            }
            scanner?.startScan(filters, settings, scanCallback!!)
            Log.i(TAG, "开始扫描... callback=$scanCallback")
        } catch (e: SecurityException) {
            Log.e(TAG, "启动扫描权限不足:", e)
            isScanning = false
            onError(Exception("蓝牙扫描权限不足，请授予位置权限"))
        } catch (e: Exception) {
            Log.e(TAG, "启动扫描异常:", e)
            isScanning = false
            onError(e)
        }
    }

    /**
     * 停止扫描
     */
    fun stopScan() {
        if (!isScanning) return
        Log.i(TAG, "stopScan() 被调用, callback=$scanCallback")
        isScanning = false
        try {
            val cb = scanCallback
            if (cb != null) {
                scanner?.stopScan(cb)
                Log.i(TAG, "扫描已停止")
            }
            scanCallback = null
        } catch (e: Exception) {
            Log.w(TAG, "停止扫描失败:", e)
        }
    }

    /**
     * 连接到指定设备
     */
    fun connectToDevice(deviceAddress: String, onError: (Exception) -> Unit) {
        connectionErrorCallback = onError
        try {
            val device = bluetoothAdapter?.getRemoteDevice(deviceAddress)
            if (device == null) {
                onError(Exception("无效的设备地址: $deviceAddress"))
                return
            }
            Log.i(TAG, "连接到设备: $deviceAddress")

            // 连接超时保护
            connectTimeoutRunnable = Runnable {
                if (!connected && gatt != null) {
                    Log.e(TAG, "连接超时")
                    closeGatt()
                    onError(Exception("连接超时"))
                }
            }
            handler.postDelayed(connectTimeoutRunnable!!, CONNECT_TIMEOUT_MS)

            gatt = device.connectGatt(context, false, gattCallback)
        } catch (e: SecurityException) {
            Log.e(TAG, "连接设备权限不足:", e)
            onError(Exception("蓝牙连接权限不足，请授予 BLUETOOTH_CONNECT 权限"))
        } catch (e: Exception) {
            Log.e(TAG, "连接设备异常:", e)
            onError(e)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            Log.i(TAG, "连接状态变化: status=$status newState=$newState")
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        connectionErrorCallback?.invoke(Exception("连接失败: status=$status"))
                        closeGatt()
                        return
                    }
                    Log.i(TAG, "已连接，发现服务...")
                    gatt.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    val wasConnected = connected
                    connected = false
                    // 切到主线程 emit，确保下游回调线程一致
                    handler.post {
                        EventBusSingleton.shared().emit("ble_disconnected")
                    }
                    // 关闭 GATT 资源，避免泄漏
                    closeGatt()
                    if (status != BluetoothGatt.GATT_SUCCESS && !wasConnected) {
                        connectionErrorCallback?.invoke(Exception("连接断开: status=$status"))
                    }
                    // 取消连接超时
                    connectTimeoutRunnable?.let { handler.removeCallbacks(it) }
                    connectTimeoutRunnable = null
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            Log.i(TAG, "服务发现完成: status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS) {
                val nusService = gatt.getService(NUS_SERVICE_UUID)
                if (nusService != null) {
                    txChar = nusService.getCharacteristic(NUS_CHAR_TX_UUID)
                    rxChar = nusService.getCharacteristic(NUS_CHAR_RX_UUID)
                    if (txChar != null && rxChar != null) {
                        enableNotification(gatt)
                    } else {
                        failConnection(Exception("未找到必要的特征值"))
                    }
                } else {
                    failConnection(Exception("未找到 NUS 服务"))
                }
            } else {
                failConnection(Exception("服务发现失败: $status"))
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            Log.i(TAG, "MTU 变更: mtu=$mtu status=$status")
            // MTU 协商完成（无论成功与否），完成连接
            finishConnection()
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (characteristic.uuid == NUS_CHAR_RX_UUID) {
                @Suppress("DEPRECATION")
                val data = characteristic.value
                if (data != null) {
                    Log.d(TAG, "收到数据, 长度: ${data.size}")
                    // 切到主线程 emit，确保下游解析在主线程执行
                    handler.post {
                        EventBusSingleton.shared().emit("ble_rx_data", data)
                    }
                }
            }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            Log.d(TAG, "onCharacteristicWrite: status=$status")
            handler.post {
                onBleWriteComplete(status)
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            Log.i(TAG, "onDescriptorWrite: uuid=${descriptor.uuid}, status=$status")
            if (descriptor.uuid == CCCD_UUID) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    // 通知已成功启用，请求 MTU
                    requestMtuAndFinish(gatt)
                } else {
                    Log.w(TAG, "CCCD 写入失败: status=$status，仍尝试完成连接")
                    // 即使 CCCD 写入失败，也尝试完成连接（部分设备兼容）
                    requestMtuAndFinish(gatt)
                }
            }
        }
    }

    private fun enableNotification(gatt: BluetoothGatt) {
        val rx = rxChar ?: run {
            failConnection(Exception("RX 特征值为空"))
            return
        }
        try {
            gatt.setCharacteristicNotification(rx, true)

            val descriptor = rx.getDescriptor(CCCD_UUID)
            if (descriptor != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    // Android 13+ 新 API
                    val result = gatt.writeDescriptor(
                        descriptor,
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    )
                    if (result != BluetoothStatusCodes.SUCCESS) {
                        Log.w(TAG, "writeDescriptor(新API) 返回: $result，尝试回退")
                        requestMtuAndFinish(gatt)
                    }
                } else {
                    @Suppress("DEPRECATION")
                    descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(descriptor)
                }
            } else {
                // 没有 CCCD descriptor，直接请求 MTU 完成连接
                requestMtuAndFinish(gatt)
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "启用通知权限不足:", e)
            // 仍有超时保护兜底
        } catch (e: Exception) {
            Log.e(TAG, "启用通知异常:", e)
        }
    }

    private fun requestMtuAndFinish(gatt: BluetoothGatt) {
        val requested = try {
            gatt.requestMtu(MTU_SIZE)
        } catch (e: Exception) {
            Log.w(TAG, "MTU 请求失败:", e)
            false
        }
        if (!requested) {
            // MTU 请求发起失败，直接完成连接
            finishConnection()
        }
        // 否则等待 onMtuChanged 回调
    }

    private fun finishConnection() {
        if (connected) return // 防止重复
        // 取消连接超时
        connectTimeoutRunnable?.let { handler.removeCallbacks(it) }
        connectTimeoutRunnable = null
        connected = true
        Log.i(TAG, "连接完成!")
        EventBusSingleton.shared().emit("ble_connected")
    }

    private fun failConnection(err: Exception) {
        connectTimeoutRunnable?.let { handler.removeCallbacks(it) }
        connectTimeoutRunnable = null
        closeGatt()
        connectionErrorCallback?.invoke(err)
    }

    /**
     * 安全关闭 GATT 资源，防止泄漏与重复关闭
     */
    @Synchronized
    private fun closeGatt() {
        val g = gatt
        if (g != null) {
            try {
                g.close()
            } catch (e: Exception) {
                Log.w(TAG, "关闭GATT异常:", e)
            }
            gatt = null
            txChar = null
            rxChar = null
        }
    }

    /**
     * 发送数据到设备
     */
    fun txData(data: ByteArray, onComplete: (() -> Unit)? = null, onError: ((Exception) -> Unit)? = null) {
        if (!connected || gatt == null || txChar == null) {
            Log.e(TAG, "txData 失败: 设备未连接")
            onError?.invoke(Exception("设备未连接"))
            return
        }

        synchronized(writeLock) {
            writeQueue.addLast(WriteRequest(data, onComplete, onError))
            if (!isWriting) {
                processWriteQueue()
            }
        }
    }

    private fun processWriteQueue() {
        synchronized(writeLock) {
            if (writeQueue.isEmpty()) {
                isWriting = false
                currentWriteRequest = null
                currentWriteOffset = 0
                return
            }

            isWriting = true
            val request = writeQueue.removeFirst()
            currentWriteRequest = request
            currentWriteOffset = 0
        }
        sendCurrentChunk()
    }

    private fun sendCurrentChunk() {
        val request = currentWriteRequest ?: return
        val gatt = this.gatt
        val tx = this.txChar
        if (gatt == null || tx == null) {
            Log.e(TAG, "sendCurrentChunk: gatt或tx为null")
            request.onError?.invoke(Exception("GATT/TX 为 null"))
            synchronized(writeLock) {
                isWriting = false
                currentWriteRequest = null
            }
            processWriteQueue()
            return
        }

        try {
            if (currentWriteOffset >= request.data.size) {
                // 全部发送完成
                Log.d(TAG, "写入完成: totalSize=${request.data.size}")
                synchronized(writeLock) {
                    isWriting = false
                    currentWriteRequest = null
                    currentWriteOffset = 0
                }
                request.onComplete?.invoke()
                processWriteQueue()
                return
            }

            val end = minOf(currentWriteOffset + TX_MTU, request.data.size)
            val chunk = request.data.copyOfRange(currentWriteOffset, end)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // Android 13+ 新 API
                val result = gatt.writeCharacteristic(
                    tx,
                    chunk,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                )
                if (result != BluetoothStatusCodes.SUCCESS) {
                    Log.e(TAG, "writeCharacteristic(新API) 失败: $result")
                    synchronized(writeLock) {
                        isWriting = false
                        currentWriteRequest = null
                    }
                    request.onError?.invoke(Exception("BLE写入失败: $result"))
                    processWriteQueue()
                    return
                }
            } else {
                @Suppress("DEPRECATION")
                tx.value = chunk
                @Suppress("DEPRECATION")
                tx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(tx)
            }
            Log.d(TAG, "BLE写入: offset=$currentWriteOffset/${request.data.size}, chunkSize=${chunk.size}")
            // 注意：不移动 currentWriteOffset，等 onCharacteristicWrite 确认后再移动
        } catch (e: SecurityException) {
            Log.e(TAG, "写入权限不足: ${e.message}")
            synchronized(writeLock) {
                isWriting = false
                currentWriteRequest = null
            }
            request.onError?.invoke(e)
            processWriteQueue()
        } catch (e: Exception) {
            Log.e(TAG, "写入异常: ${e.message}", e)
            synchronized(writeLock) {
                isWriting = false
                currentWriteRequest = null
            }
            request.onError?.invoke(e)
            processWriteQueue()
        }
    }

    /**
     * BLE 写入完成回调 - 由 GATT 回调触发
     */
    fun onBleWriteComplete(status: Int) {
        val request = currentWriteRequest ?: return

        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.e(TAG, "BLE写入失败: status=$status")
            synchronized(writeLock) {
                isWriting = false
                currentWriteRequest = null
                currentWriteOffset = 0
            }
            request.onError?.invoke(Exception("BLE写入失败: status=$status"))
            processWriteQueue()
            return
        }

        // 写入成功，移动到下一个chunk
        currentWriteOffset = minOf(currentWriteOffset + TX_MTU, request.data.size)
        Log.d(TAG, "BLE写入确认: nextOffset=$currentWriteOffset/${request.data.size}")
        sendCurrentChunk()
    }

    /**
     * 断开连接
     */
    fun disconnect() {
        connected = false
        connectTimeoutRunnable?.let { handler.removeCallbacks(it) }
        connectTimeoutRunnable = null
        val g = gatt
        if (g != null) {
            try {
                g.disconnect()
            } catch (e: SecurityException) {
                Log.w(TAG, "断开连接权限不足:", e)
            } catch (e: Exception) {
                Log.w(TAG, "断开连接异常:", e)
            }
        }
        // close 由 onConnectionStateChange 回调触发；加超时兜底防止回调不触发
        handler.postDelayed({
            closeGatt()
        }, 500)
        // 清空写入队列
        synchronized(writeLock) {
            writeQueue.clear()
            isWriting = false
            currentWriteRequest = null
            currentWriteOffset = 0
        }
    }

    fun isConnected(): Boolean = connected

    /**
     * 从 ScanResult 中获取设备名称
     * 手动解析 scanRecord 原始字节，支持 AD Type 0x08 (Shortened Local Name) 和 0x09 (Complete Local Name)
     * 使用缓存记住已解析的名称
     */
    private fun getDeviceName(result: ScanResult): String {
        val address = result.device.address

        // 先检查缓存
        synchronized(nameCache) {
            nameCache[address]?.let {
                return it
            }
        }

        val bytes = result.scanRecord?.bytes
        if (bytes != null) {
            var i = 0
            while (i < bytes.size) {
                val length = bytes[i].toInt() and 0xFF
                if (length == 0) break
                if (i + length >= bytes.size) break
                val type = bytes[i + 1].toInt() and 0xFF
                // AD Type 0x08 = Shortened Local Name, 0x09 = Complete Local Name
                if (type == 0x08 || type == 0x09) {
                    val nameBytes = bytes.copyOfRange(i + 2, i + 1 + length)
                    val name = String(nameBytes, Charsets.UTF_8).trim()
                    if (name.isNotEmpty()) {
                        Log.d(TAG, "从 scanRecord 解析到名称: '$name' (type=0x${type.toString(16)})")
                        synchronized(nameCache) { nameCache[address] = name }
                        return name
                    }
                }
                i += length + 1
            }
        }
        // 回退到 device.name（需要 BLUETOOTH_CONNECT 权限）
        return try {
            val name = result.device.name
            if (!name.isNullOrEmpty()) {
                synchronized(nameCache) { nameCache[address] = name }
                name
            } else {
                "Unknown"
            }
        } catch (e: SecurityException) {
            "Unknown"
        }
    }
}
