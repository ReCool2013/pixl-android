package com.pixl.manager

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.pixl.manager.ble.BleManager
import com.pixl.manager.ble.BleProtocol
import com.pixl.manager.ble.ScanDevice
import com.pixl.manager.model.*
import com.pixl.manager.ui.DeviceAdapter
import com.pixl.manager.ui.FileAdapter
import com.pixl.manager.util.EventBus
import com.pixl.manager.util.EventBusSingleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val REQ_PERMISSIONS = 1001
        private const val PREF_DEVICE_ADDR = "saved_device_addr"
        private const val PREF_DEVICE_NAME = "saved_device_name"
    }

    // EventBus 监听器引用，用于 onDestroy 移除，防止内存泄漏
    private var connectedListener: EventBus.Listener? = null
    private var disconnectedListener: EventBus.Listener? = null

    // Activity Result API 替代已废弃的 startActivityForResult
    private val uploadLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            result.data?.data?.let { uri ->
                val fileName = getFileNameFromUri(uri) ?: "unknown"
                uploadFile(uri, fileName)
            }
        }
    }

    private val saveLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val saveUri = result.data?.data
            val fileData = pendingDownloadData
            if (saveUri != null && fileData != null) {
                saveFileToUri(saveUri, fileData)
            }
        }
        pendingDownloadData = null
        pendingDownloadName = ""
    }

    // BLE
    private lateinit var bleManager: BleManager
    private lateinit var protocol: BleProtocol

    // UI
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var bleAddrText: TextView
    private lateinit var btnConnect: Button
    private lateinit var toolbar: View
    private lateinit var btnUp: TextView
    private lateinit var btnRefresh: TextView
    private lateinit var btnNewFolder: TextView
    private lateinit var btnUpload: TextView
    private lateinit var btnDelete: TextView
    private lateinit var pathBar: TextView
    private lateinit var loadingBar: ProgressBar
    private lateinit var fileList: RecyclerView
    private lateinit var emptyState: View

    // Adapter
    private lateinit var fileAdapter: FileAdapter

    // State
    private var connected = false
    private var deviceVersion = ""
    private var currentDir = ""
    private var pendingDownloadData: ByteArray? = null
    private var pendingDownloadName: String = ""
    private var connectingDevice: ScanDevice? = null

    // 已保存设备 SharedPreferences
    private val prefs: SharedPreferences by lazy {
        getSharedPreferences("pixl_ble", Context.MODE_PRIVATE)
    }

    private fun saveDevice(device: ScanDevice) {
        prefs.edit()
            .putString(PREF_DEVICE_ADDR, device.deviceId)
            .putString(PREF_DEVICE_NAME, device.name)
            .apply()
        Log.i(TAG, "已保存设备: ${device.name} (${device.deviceId})")
    }

    private fun getSavedDevice(): ScanDevice? {
        val addr = prefs.getString(PREF_DEVICE_ADDR, null) ?: return null
        val name = prefs.getString(PREF_DEVICE_NAME, null) ?: return null
        return ScanDevice(addr, name, 0)
    }

    private fun clearSavedDevice() {
        prefs.edit().remove(PREF_DEVICE_ADDR).remove(PREF_DEVICE_NAME).apply()
        Log.i(TAG, "已清除保存的设备")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 应用语言设置
        val lang = SettingsActivity.getSavedLang(this)
        lastAppliedLang = lang
        SettingsActivity.applyLanguage(this, lang)

        setContentView(R.layout.activity_main)

        initViews()
        initBLE()
        initFileList()
        checkPermissions()
    }

    override fun onDestroy() {
        super.onDestroy()
        // 移除 EventBus 监听器，防止内存泄漏
        connectedListener?.let { EventBusSingleton.shared().removeListener(it) }
        connectedListener = null
        disconnectedListener?.let { EventBusSingleton.shared().removeListener(it) }
        disconnectedListener = null
        // 销毁协议层，移除其 EventBus 监听器
        protocol.destroy()
        if (bleManager.isConnected()) {
            bleManager.disconnect()
        }
    }

    override fun onResume() {
        super.onResume()
        // 检查语言是否切换，如果切换则重建Activity
        val currentLang = SettingsActivity.getSavedLang(this)
        if (currentLang != lastAppliedLang) {
            lastAppliedLang = currentLang
            recreate()
        } else {
            // 语言未切换，只刷新连接状态UI
            updateConnectionUI()
        }
    }

    private var lastAppliedLang: String? = null

    // ============ 初始化 ============

    private fun initViews() {
        statusDot = findViewById(R.id.statusDot)
        statusText = findViewById(R.id.statusText)
        bleAddrText = findViewById(R.id.bleAddrText)
        btnConnect = findViewById(R.id.btnConnect)
        toolbar = findViewById(R.id.toolbar)
        btnUp = findViewById(R.id.btnUp)
        btnRefresh = findViewById(R.id.btnRefresh)
        btnNewFolder = findViewById(R.id.btnNewFolder)
        btnUpload = findViewById(R.id.btnUpload)
        btnDelete = findViewById(R.id.btnDelete)
        pathBar = findViewById(R.id.pathBar)
        loadingBar = findViewById(R.id.loadingBar)
        fileList = findViewById(R.id.fileList)
        emptyState = findViewById(R.id.emptyState)

        btnConnect.setOnClickListener { onConnectClick() }
        findViewById<TextView>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        btnUp.setOnClickListener { onUpClick() }
        btnRefresh.setOnClickListener { onRefreshClick() }
        btnNewFolder.setOnClickListener { onNewFolderClick() }
        btnUpload.setOnClickListener { onUploadClick() }
        btnDelete.setOnClickListener { onDeleteClick() }
    }

    private fun initBLE() {
        bleManager = BleManager(this)
        protocol = BleProtocol()
        protocol.init(bleManager)

        connectedListener = EventBusSingleton.shared().addListener("ble_connected") {
            runOnUiThread { onBleConnected() }
        }
        disconnectedListener = EventBusSingleton.shared().addListener("ble_disconnected") {
            runOnUiThread { onBleDisconnected() }
        }
    }

    private fun initFileList() {
        fileAdapter = FileAdapter(
            onItemClick = { file, action -> onFileItemClick(file, action) },
            onItemLongClick = { file, pos -> onFileItemLongClick(file, pos) },
            onSelectionChanged = { count -> updateDeleteButton(count) }
        )
        fileList.layoutManager = LinearLayoutManager(this)
        fileList.adapter = fileAdapter
    }

    // ============ 权限 ============

    private fun checkPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Android 12+ 只需 BLE 权限（已声明 neverForLocation）
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            // Android 11 及以下需要位置权限用于 BLE 扫描
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
            perms.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        val needed = perms.filter {
            ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            val denied = permissions.zip(grantResults.toList()).filter { it.second != PackageManager.PERMISSION_GRANTED }
            if (denied.isNotEmpty()) {
                Log.w(TAG, "权限被拒绝: ${denied.map { it.first }}")
                Toast.makeText(this, R.string.error_permission_denied, Toast.LENGTH_LONG).show()
            } else {
                Log.i(TAG, "所有权限已授予")
            }
        }
    }

    // ============ BLE 连接 ============

    private fun onConnectClick() {
        if (connected) {
            bleManager.disconnect()
        } else {
            if (!hasRequiredPermissions()) {
                Log.w(TAG, "权限未授予，请求权限...")
                checkPermissions()
                Toast.makeText(this, R.string.error_permission_denied, Toast.LENGTH_LONG).show()
                return
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && !isLocationEnabled()) {
                Log.w(TAG, "位置服务未开启")
                Toast.makeText(this, R.string.error_location_disabled, Toast.LENGTH_LONG).show()
                try {
                    startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                } catch (e: Exception) {
                    Log.e(TAG, "无法打开位置设置", e)
                }
                return
            }
            // 检查是否有已保存的设备
            val savedDevice = getSavedDevice()
            if (savedDevice != null) {
                showSavedDeviceDialog(savedDevice)
            } else {
                showDeviceScanDialog()
            }
        }
    }

    /**
     * 显示已保存设备对话框 - 点击设备项直接连接，或重新搜索
     */
    private fun showSavedDeviceDialog(savedDevice: ScanDevice) {
        // 构建可点击的设备项视图
        val deviceView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 16)
        }

        val nameView = TextView(this).apply {
            text = savedDevice.name
            textSize = 16f
            setTextColor(getColor(R.color.text_primary))
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        val addrView = TextView(this).apply {
            text = savedDevice.deviceId
            textSize = 13f
            setTextColor(getColor(R.color.text_hint))
            setPadding(0, 12, 0, 0)
        }
        val hintView = TextView(this).apply {
            text = getString(R.string.saved_device_tap_connect)
            textSize = 13f
            setTextColor(getColor(R.color.color_primary))
            setPadding(0, 24, 0, 0)
        }

        deviceView.addView(nameView)
        deviceView.addView(addrView)
        deviceView.addView(hintView)

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.saved_device_title)
            .setView(deviceView)
            .setNegativeButton(R.string.btn_cancel, null)
            .setNeutralButton(R.string.scan_rescan_new) { _, _ ->
                showDeviceScanDialog()
            }
            .create()

        dialog.show()

        // 点击设备区域直接连接
        deviceView.setOnClickListener {
            statusText.text = getString(R.string.saved_device_connecting)
            dialog.dismiss()
            startConnect(savedDevice)
        }
    }

    private fun hasRequiredPermissions(): Boolean {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
            perms.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        return perms.all {
            ActivityCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun isLocationEnabled(): Boolean {
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return lm.isLocationEnabled
        }
        // API 26-27 回退检查
        return lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
               lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }

    private fun showDeviceScanDialog() {
        val deviceList = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
        }
        var scanDialog: AlertDialog? = null
        val deviceAdapter = DeviceAdapter { device ->
            bleManager.stopScan()
            scanDialog?.setOnDismissListener(null)
            scanDialog?.dismiss()
            startConnect(device)
        }
        deviceList.adapter = deviceAdapter

        val emptyView = TextView(this).apply {
            text = getString(R.string.scan_scanning)
            textSize = 14f
            setPadding(48, 48, 48, 48)
        }

        val container = FrameLayout(this).apply {
            addView(deviceList)
            addView(emptyView)
            deviceList.visibility = View.GONE
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.scan_title)
            .setView(container)
            .setCancelable(false)
            .setNegativeButton(R.string.btn_cancel) { d, _ ->
                bleManager.stopScan()
                d.dismiss()
            }
            .setNeutralButton(R.string.scan_rescan) { _, _ ->
                // 占位，实际逻辑在 show() 后覆盖
            }
            .setOnDismissListener {
                Log.i(TAG, "扫描对话框被dismiss")
                bleManager.stopScan()
            }
            .create()
        scanDialog = dialog
        dialog.show()

        // 覆盖重新扫描按钮，防止对话框自动关闭
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            deviceAdapter.clear()
            emptyView.visibility = View.VISIBLE
            emptyView.text = getString(R.string.scan_scanning)
            deviceList.visibility = View.GONE
            startScan(deviceAdapter, emptyView, deviceList)
        }

        Log.i(TAG, "扫描对话框已显示, isShowing=${dialog.isShowing}")
        startScan(deviceAdapter, emptyView, deviceList)
    }

    private fun startScan(deviceAdapter: DeviceAdapter, emptyView: TextView, deviceList: RecyclerView) {
        Log.i(TAG, "开始扫描...")
        bleManager.startScan(
            onDeviceFound = { device ->
                runOnUiThread {
                    Log.i(TAG, "UI: 添加设备 ${device.name} (${device.deviceId})")
                    deviceAdapter.addDevice(device)
                    // 确保列表可见
                    if (emptyView.visibility == View.VISIBLE && deviceAdapter.itemCount > 0) {
                        emptyView.visibility = View.GONE
                        deviceList.visibility = View.VISIBLE
                    }
                }
            },
            onComplete = { devices ->
                runOnUiThread {
                    if (devices.isEmpty()) {
                        emptyView.visibility = View.VISIBLE
                        emptyView.text = getString(R.string.scan_no_device)
                    } else {
                        emptyView.visibility = View.GONE
                    }
                }
            },
            onError = { err ->
                runOnUiThread {
                    emptyView.visibility = View.VISIBLE
                    emptyView.text = getString(R.string.scan_err) + err.message
                    Toast.makeText(this, getString(R.string.scan_err) + err.message, Toast.LENGTH_LONG).show()
                }
            }
        )
    }

    private fun startConnect(device: ScanDevice) {
        connectingDevice = device
        statusText.text = getString(R.string.conn_connecting)
        bleManager.connectToDevice(device.deviceId, onError = { err ->
            runOnUiThread {
                Toast.makeText(this, getString(R.string.conn_failed) + " " + err.message, Toast.LENGTH_LONG).show()
                connectingDevice = null
                updateConnectionUI()
            }
        })
    }

    private fun onBleConnected() {
        connected = true
        // 保存当前连接的设备
        connectingDevice?.let { saveDevice(it) }
        connectingDevice = null
        Toast.makeText(this, R.string.conn_success, Toast.LENGTH_SHORT).show()
        updateConnectionUI()

        protocol.getVersion(onComplete = { res: BleProtocol.ResultPacket ->
            @Suppress("UNCHECKED_CAST")
            val data = res.data as Map<String, String>
            val ver = data["ver"] ?: ""
            val bleAddr = data["ble_addr"] ?: ""

            runOnUiThread {
                statusText.text = getString(R.string.status_connected) + ver
                deviceVersion = ver
                bleAddrText.text = bleAddr
                bleAddrText.visibility = View.VISIBLE

                if (ver.startsWith("2.0.0")) {
                    AlertDialog.Builder(this)
                        .setTitle(R.string.oldfirm_title)
                        .setMessage(R.string.oldfirm_msg)
                        .setPositiveButton(R.string.btn_ok, null)
                        .show()
                }

                reloadDrive()
            }
        }, onError = { err: Exception ->
            runOnUiThread {
                Toast.makeText(this, getString(R.string.error_get_version, err.message), Toast.LENGTH_SHORT).show()
            }
        })
    }

    private fun onBleDisconnected() {
        connected = false
        currentDir = ""
        runOnUiThread {
            Toast.makeText(this, R.string.conn_disconnected, Toast.LENGTH_SHORT).show()
            updateConnectionUI()
            fileAdapter.submitList(emptyList())
            toolbar.visibility = View.GONE
            pathBar.visibility = View.GONE
            emptyState.visibility = View.VISIBLE
            fileList.visibility = View.GONE
        }
    }

    private fun updateConnectionUI() {
        if (connected) {
            statusDot.setBackgroundResource(R.drawable.circle_green)
            statusText.text = getString(R.string.status_connected) + deviceVersion
            btnConnect.text = getString(R.string.conn_disconnect)
            emptyState.visibility = View.GONE
            fileList.visibility = View.VISIBLE
        } else {
            statusDot.setBackgroundResource(R.drawable.circle_gray)
            statusText.text = getString(R.string.conn_connect)
            bleAddrText.visibility = View.GONE
            btnConnect.text = getString(R.string.conn_connect)
            toolbar.visibility = View.GONE
            pathBar.visibility = View.GONE
            emptyState.visibility = View.VISIBLE
            fileList.visibility = View.GONE
        }
    }

    // ============ 文件浏览 ============

    private fun reloadDrive() {
        setLoading(true)
        protocol.vfsGetDriveList(onComplete = { res: BleProtocol.ResultPacket ->
            @Suppress("UNCHECKED_CAST")
            val drives = (res.data as? List<DriveInfo>) ?: emptyList()
            val files = drives.map { d ->
                FileInfo(d.displayName, d.totalSize, -1, extra = d.sizeText) // type=-1 表示 DRIVE
            }.sortedBy { it.name }
            runOnUiThread {
                setLoading(false)
                currentDir = ""
                fileAdapter.submitList(files)
                updateToolbar()
            }
        }, onError = { err: Exception ->
            runOnUiThread {
                setLoading(false)
                Toast.makeText(this, "获取磁盘失败: ${err.message}", Toast.LENGTH_SHORT).show()
            }
        })
    }

    private fun reloadFolder() {
        setLoading(true)
        protocol.vfsReadFolder(currentDir, onComplete = { res: BleProtocol.ResultPacket ->
            @Suppress("UNCHECKED_CAST")
            val files = (res.data as? List<FileInfo>) ?: emptyList()
            val sorted = files.sortedWith(compareBy<FileInfo> {
                if (it.isDirectory) 0 else 1
            }.thenBy { it.name })
            runOnUiThread {
                setLoading(false)
                fileAdapter.submitList(sorted)
                updateToolbar()
            }
        }, onError = { err: Exception ->
            runOnUiThread {
                setLoading(false)
                Toast.makeText(this, "读取失败: ${err.message}", Toast.LENGTH_SHORT).show()
            }
        })
    }

    private fun updateToolbar() {
        toolbar.visibility = View.VISIBLE
        pathBar.visibility = View.VISIBLE
        pathBar.text = if (currentDir.isEmpty()) "" else currentDir

        if (currentDir.isEmpty()) {
            // 磁盘列表模式
            btnUp.visibility = View.GONE
            btnNewFolder.visibility = View.GONE
            btnUpload.visibility = View.GONE
            btnDelete.visibility = View.GONE
        } else {
            // 文件夹模式
            btnUp.visibility = View.VISIBLE
            btnNewFolder.visibility = View.VISIBLE
            btnUpload.visibility = View.VISIBLE
            updateDeleteButton(fileAdapter.getSelectedCount())
        }
    }

    private fun updateDeleteButton(count: Int) {
        if (currentDir.isEmpty()) {
            btnDelete.visibility = View.GONE
        } else if (count > 0) {
            btnDelete.visibility = View.VISIBLE
            btnDelete.text = getString(R.string.btn_delete_count, count)
        } else {
            btnDelete.visibility = View.GONE
        }
    }

    // ============ 文件点击 ============

    private fun onFileItemClick(file: FileInfo, action: Int) {
        Log.i(TAG, "onFileItemClick: file=${file.name}, isDrive=${file.isDrive}, isDir=${file.isDirectory}, action=$action")
        when {
            // 操作菜单动作
            action == FileAdapter.ACTION_SHARE -> onShareFile(file)
            action == FileAdapter.ACTION_RENAME -> onRenameFile(file)
            action == FileAdapter.ACTION_PROPS -> onEditMeta(file)
            action == FileAdapter.ACTION_DELETE -> onDeleteFile(file)
            action == FileAdapter.ACTION_FORMAT -> onFormatDrive(file)
            // 选择模式
            fileAdapter.selectionMode -> {
                // 已在 adapter 中处理
            }
            // 普通点击
            file.isDrive -> {
                // 磁盘 - 进入磁盘
                val driveLetter = file.name.first()
                currentDir = "$driveLetter:/"
                reloadFolder()
            }
            file.isDirectory -> {
                // 文件夹 - 进入
                currentDir = protocol.appendSegment(currentDir, file.name)
                reloadFolder()
            }
            else -> {
                // 普通文件 - 下载
                downloadFile(file.name)
            }
        }
    }

    private fun onFileItemLongClick(file: FileInfo, pos: Int) {
        // 长按显示操作菜单（重命名、删除等）
        fileAdapter.toggleExpand(pos)
    }

    // ============ 工具栏操作 ============

    private fun onUpClick() {
        if (currentDir.isEmpty()) return
        val prefix = currentDir.substring(0, 2)
        val path = currentDir.substring(2)
        if (path == "/") {
            currentDir = ""
            reloadDrive()
        } else {
            val lastSlash = path.lastIndexOf('/')
            currentDir = if (lastSlash <= 0) {
                "$prefix/"
            } else {
                "$prefix${path.substring(0, lastSlash)}"
            }
            reloadFolder()
        }
    }

    private fun onRefreshClick() {
        if (currentDir.isEmpty()) reloadDrive() else reloadFolder()
    }

    private fun onNewFolderClick() {
        val input = EditText(this).apply {
            hint = getString(R.string.newfolder_hint)
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.newfolder_title)
            .setMessage(R.string.newfolder_msg)
            .setView(input)
            .setPositiveButton(R.string.btn_ok) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    Toast.makeText(this, R.string.newfolder_empty, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                setLoading(true)
                val path = protocol.appendSegment(currentDir, name)
                protocol.vfsCreateFolder(path, onComplete = { res: BleProtocol.ResultPacket ->
                    runOnUiThread {
                        if (res.status == 0) {
                            reloadFolder()
                        } else {
                            setLoading(false)
                            Toast.makeText(this, getString(R.string.newfolder_err) + res.status, Toast.LENGTH_SHORT).show()
                        }
                    }
                }, onError = { err: Exception ->
                    runOnUiThread {
                        setLoading(false)
                        Toast.makeText(this, getString(R.string.newfolder_err) + err.message, Toast.LENGTH_SHORT).show()
                    }
                })
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun onUploadClick() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        uploadLauncher.launch(intent)
    }

    private fun onDeleteClick() {
        val selected = fileAdapter.getSelectedFiles()
        if (selected.isEmpty()) return

        AlertDialog.Builder(this)
            .setTitle(R.string.del_title)
            .setMessage(getString(R.string.del_msg) + selected.size + getString(R.string.del_msg_end))
            .setPositiveButton(R.string.btn_ok) { _, _ ->
                setLoading(true)
                var done = 0
                selected.forEach { file ->
                    val path = protocol.appendSegment(currentDir, file.name)
                    protocol.vfsRemove(path, onComplete = { res: BleProtocol.ResultPacket ->
                        runOnUiThread {
                            if (++done == selected.size) {
                                fileAdapter.exitSelectionMode()
                                reloadFolder()
                            }
                        }
                    }, onError = { _: Exception ->
                        runOnUiThread {
                            if (++done == selected.size) {
                                fileAdapter.exitSelectionMode()
                                reloadFolder()
                            }
                        }
                    })
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    // ============ 文件操作 ============

    private fun onShareFile(file: FileInfo) {
        if (file.isDirectory) {
            Toast.makeText(this, R.string.only_file, Toast.LENGTH_SHORT).show()
            return
        }
        // 先下载再分享
        downloadFile(file.name, shareAfterDownload = true)
    }

    private fun onRenameFile(file: FileInfo) {
        val input = EditText(this).apply {
            hint = getString(R.string.rename_hint)
            setPadding(48, 32, 48, 32)
            setText(file.name)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.rename_title)
            .setMessage(R.string.rename_msg)
            .setView(input)
            .setPositiveButton(R.string.btn_ok) { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isEmpty() || newName == file.name) return@setPositiveButton
                setLoading(true)
                val oldPath = protocol.appendSegment(currentDir, file.name)
                val newPath = protocol.appendSegment(currentDir, newName)
                protocol.vfsRename(oldPath, newPath, onComplete = { res: BleProtocol.ResultPacket ->
                    runOnUiThread {
                        if (res.status == 0) reloadFolder()
                        else {
                            setLoading(false)
                            Toast.makeText(this, R.string.rename_err, Toast.LENGTH_SHORT).show()
                        }
                    }
                }, onError = { err: Exception ->
                    runOnUiThread {
                        setLoading(false)
                        Toast.makeText(this, R.string.rename_err, Toast.LENGTH_SHORT).show()
                    }
                })
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun onEditMeta(file: FileInfo) {
        if (file.isDirectory) {
            Toast.makeText(this, R.string.only_file, Toast.LENGTH_SHORT).show()
            return
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 16)
        }

        val notesInput = EditText(this).apply {
            hint = getString(R.string.meta_enter_msg)
            setText(file.meta.notes)
        }
        container.addView(notesInput)

        val hideCheck = CheckBox(this).apply {
            text = getString(R.string.meta_hide)
            isChecked = file.meta.flags.hide
            setPadding(0, 16, 0, 8)
        }
        container.addView(hideCheck)

        val readonlyCheck = CheckBox(this).apply {
            text = getString(R.string.meta_readonly)
            isChecked = file.meta.flags.readonly
            setPadding(0, 8, 0, 16)
        }
        container.addView(readonlyCheck)

        AlertDialog.Builder(this)
            .setTitle(R.string.meta_title)
            .setView(container)
            .setPositiveButton(R.string.btn_ok) { _, _ ->
                setLoading(true)
                val meta = FileMeta(
                    notes = notesInput.text.toString(),
                    flags = FileFlags(hide = hideCheck.isChecked, readonly = readonlyCheck.isChecked),
                    amiibo = file.meta.amiibo
                )
                val path = protocol.appendSegment(currentDir, file.name)
                protocol.vfsUpdateMeta(path, meta, onComplete = { res: BleProtocol.ResultPacket ->
                    runOnUiThread {
                        if (res.status == 0) reloadFolder()
                        else {
                            setLoading(false)
                            Toast.makeText(this, R.string.meta_err_update, Toast.LENGTH_SHORT).show()
                        }
                    }
                }, onError = { err: Exception ->
                    runOnUiThread {
                        setLoading(false)
                        Toast.makeText(this, err.message ?: "Error", Toast.LENGTH_SHORT).show()
                    }
                })
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun onDeleteFile(file: FileInfo) {
        AlertDialog.Builder(this)
            .setTitle(R.string.del_title)
            .setMessage(getString(R.string.del_msg) + file.name + getString(R.string.del_msg_end))
            .setPositiveButton(R.string.btn_ok) { _, _ ->
                setLoading(true)
                val path = protocol.appendSegment(currentDir, file.name)
                protocol.vfsRemove(path, onComplete = { res: BleProtocol.ResultPacket ->
                    runOnUiThread {
                        if (res.status == 0) {
                            Toast.makeText(this, R.string.del_ok, Toast.LENGTH_SHORT).show()
                            reloadFolder()
                        } else {
                            setLoading(false)
                            Toast.makeText(this, getString(R.string.del_err) + res.status, Toast.LENGTH_SHORT).show()
                        }
                    }
                }, onError = { err: Exception ->
                    runOnUiThread {
                        setLoading(false)
                        Toast.makeText(this, R.string.del_err, Toast.LENGTH_SHORT).show()
                    }
                })
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun onFormatDrive(file: FileInfo) {
        val driveName = file.name
        AlertDialog.Builder(this)
            .setTitle(R.string.format_title)
            .setMessage(
                getString(R.string.format_msg1) + driveName + getString(R.string.format_msg2) + "\n" +
                getString(R.string.format_msg3) + "\n" + getString(R.string.format_msg4)
            )
            .setPositiveButton(R.string.btn_ok) { _, _ ->
                setLoading(true)
                protocol.vfsDriveFormat(driveName.first(), onComplete = {
                    runOnUiThread {
                        Toast.makeText(this, R.string.format_ok, Toast.LENGTH_SHORT).show()
                        reloadDrive()
                    }
                }, onError = { err: Exception ->
                    runOnUiThread {
                        setLoading(false)
                        Toast.makeText(this, R.string.format_err, Toast.LENGTH_SHORT).show()
                    }
                })
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    // ============ 上传/下载 ============

    private fun downloadFile(fileName: String, shareAfterDownload: Boolean = false) {
        Log.i(TAG, "downloadFile: fileName=$fileName, currentDir=$currentDir")
        setLoading(true)
        val path = protocol.appendSegment(currentDir, fileName)
        protocol.vfsHelperReadFile(path, { data ->
            runOnUiThread {
                setLoading(false)
                if (data.isEmpty()) {
                    Toast.makeText(this, R.string.download_empty, Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                if (shareAfterDownload) {
                    shareFile(fileName, data)
                } else {
                    pendingDownloadData = data
                    pendingDownloadName = fileName
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_TITLE, fileName)
                    }
                    saveLauncher.launch(intent)
                }
            }
        }, { err ->
            runOnUiThread {
                setLoading(false)
                Toast.makeText(this, R.string.download_err, Toast.LENGTH_SHORT).show()
            }
        })
    }

    private fun shareFile(fileName: String, data: ByteArray) {
        try {
            // 保存到缓存目录
            val cacheFile = java.io.File(cacheDir, fileName)
            cacheFile.writeBytes(data)

            val uri = androidx.core.content.FileProvider.getUriForFile(
                this,
                "${packageName}.fileprovider",
                cacheFile
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "*/*"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TITLE, fileName)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, getString(R.string.action_share)))
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.error_share_failed, e.message ?: ""), Toast.LENGTH_SHORT).show()
        }
    }

    private fun uploadFile(uri: Uri, fileName: String) {
        Log.i(TAG, "uploadFile: uri=$uri, fileName=$fileName, currentDir=$currentDir")
        setLoading(true)
        // 文件读取放到后台线程，避免阻塞主线程导致 ANR
        lifecycleScope.launch {
            val fileData = withContext(Dispatchers.IO) {
                try {
                    val inputStream: InputStream = contentResolver.openInputStream(uri)
                        ?: return@withContext null
                    val buffer = ByteArrayOutputStream()
                    val tmp = ByteArray(8192)
                    var read: Int
                    while (inputStream.read(tmp).also { read = it } != -1) {
                        buffer.write(tmp, 0, read)
                    }
                    inputStream.close()
                    buffer.toByteArray()
                } catch (e: Exception) {
                    Log.e(TAG, "读取文件失败", e)
                    null
                }
            }

            if (fileData == null) {
                setLoading(false)
                Toast.makeText(this@MainActivity, R.string.upload_reading_err, Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (fileData.isEmpty()) {
                setLoading(false)
                Toast.makeText(this@MainActivity, R.string.download_empty, Toast.LENGTH_SHORT).show()
                return@launch
            }

            Log.i(TAG, "uploadFile: fileData.size=${fileData.size} bytes")
            val path = protocol.appendSegment(currentDir, fileName)

            protocol.vfsHelperWriteFile(
                path, fileData,
                { written: Long, total: Long ->
                    runOnUiThread {
                        val pct = (written * 100 / total).toInt()
                        statusText.text = getString(R.string.status_uploading, pct)
                    }
                },
                {
                    runOnUiThread {
                        setLoading(false)
                        Toast.makeText(this@MainActivity,
                            getString(R.string.upload_success), Toast.LENGTH_SHORT).show()
                        updateConnectionUI()
                        reloadFolder()
                    }
                },
                { err: Exception ->
                    runOnUiThread {
                        setLoading(false)
                        Toast.makeText(this@MainActivity,
                            getString(R.string.upload_err) + ": " + err.message, Toast.LENGTH_SHORT).show()
                        updateConnectionUI()
                    }
                }
            )
        }
    }

    private fun saveFileToUri(uri: Uri, data: ByteArray) {
        try {
            contentResolver.openOutputStream(uri)?.use { os ->
                os.write(data)
                os.flush()
            }
            Toast.makeText(this, R.string.download_success, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, R.string.download_save_err, Toast.LENGTH_SHORT).show()
        }
    }

    private fun getFileNameFromUri(uri: Uri): String? {
        var name: String? = null
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (nameIdx >= 0) {
                    name = cursor.getString(nameIdx)
                }
            }
        }
        return name ?: uri.lastPathSegment
    }

    // ============ UI 辅助 ============

    private fun setLoading(loading: Boolean) {
        loadingBar.visibility = if (loading) View.VISIBLE else View.GONE
    }
}
