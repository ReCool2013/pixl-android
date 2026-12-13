# PixlManager

Pixl.js 蓝牙设备文件管理器 —— 基于 Web Bluetooth API 移植的 Android 原生应用，通过 BLE 蓝牙与 Pixl.js 设备通信，实现文件浏览、上传、下载、删除、重命名及元信息编辑等功能。

## 功能特性

- **BLE 蓝牙连接** — 自动扫描、连接 Pixl.js 设备，支持设备记忆（自动连接上次使用的设备）
- **文件浏览** — 磁盘列表 → 文件夹 → 文件，多级目录导航
- **文件上传** — 从手机选择文件上传到设备，支持多文件批量上传和整文件夹上传（自动在设备上创建目录结构）
- **文件下载** — 从设备下载文件到手机
- **文件管理** — 删除、重命名、新建文件夹、格式化磁盘，支持「全选」一键批量删除
- **元信息编辑** — 编辑文件备注、隐藏/只读属性
- **文件分享** — 下载后通过系统分享
- **多语言支持** — 简体中文 / 繁體中文 / English

## 技术栈

| 项目 | 技术 |
|------|------|
| 语言 | Kotlin 1.9.20 |
| 最低版本 | Android 8.0 (API 26) |
| 目标版本 | Android 14 (API 34) |
| 构建工具 | Gradle 8.2 (Kotlin DSL) |
| AGP | 8.2.0 |
| UI | Material Design 3 + RecyclerView |
| 异步 | Kotlin Coroutines + lifecycleScope |
| 通信协议 | Nordic UART Service (NUS) over BLE GATT |

## 项目结构

```
app/src/main/java/com/pixl/manager/
├── MainActivity.kt          # 主界面：文件浏览 + BLE 连接管理
├── SettingsActivity.kt      # 设置页：语言切换 + 关于 + 使用说明
├── ble/
│   ├── BleManager.kt        # BLE 底层：扫描、GATT 连接、特征值读写
│   └── BleProtocol.kt       # 协议层：NUS 命令封装（VFS 操作、文件传输）
├── model/
│   ├── DriveInfo.kt         # 磁盘信息模型
│   ├── FileInfo.kt          # 文件信息模型
│   └── FileMeta.kt          # 文件元信息模型
├── ui/
│   ├── DeviceAdapter.kt     # 蓝牙设备列表适配器
│   └── FileAdapter.kt       # 文件列表适配器（支持选择模式）
└── util/
    ├── ByteBuffer.kt        # 字节缓冲区工具
    ├── DevicePath.kt        # 设备路径校验与按字节截断
    ├── DocumentTreeScanner.kt # 通过 SAF 递归扫描本地文件夹
    ├── EventBus.kt          # 线程安全事件总线
    └── UploadPlanner.kt     # 上传计划：本地选择 → 设备路径
```

## 构建运行

### 环境要求

- Android Studio Hedgehog (2023.1.1) 或更高版本
- JDK 17
- Android SDK 34

### 步骤

```bash
# 克隆项目
git clone <repo-url>
cd pixl-android

# 编译 Debug 版本
./gradlew assembleDebug

# APK 输出路径
# app/build/outputs/apk/debug/app-debug.apk
```
## 使用说明

1. 确保 Pixl.js 设备已开机
2. 打开应用，点击 **连接** 按钮
3. 在弹出的设备列表中选择目标设备（首次连接后会自动保存）
4. 连接成功后即可浏览和管理设备文件
5. 支持上传 / 下载 / 删除 / 重命名 / 格式化 / 编辑元信息
6. 上传支持多选文件，也可以直接选择整个文件夹（保留目录结构；路径超过设备限制时自动截断，放不下的文件会提示跳过）
7. 列表右上角提供「全选 / 取消全选」，可一键选中当前目录全部内容后批量删除

## 截图
<img width="419" height="875" alt="image" src="https://github.com/user-attachments/assets/09b1812e-7581-4868-b1c8-ff2991af68af" />
<img width="419" height="875" alt="image" src="https://github.com/user-attachments/assets/f296665f-79c2-4afd-8d2c-d0252cad9ee0" />


## 权限说明

| 权限 | 用途 | 适用版本 |
|------|------|----------|
| `BLUETOOTH_SCAN` | 扫描 BLE 设备 | Android 12+ |
| `BLUETOOTH_CONNECT` | 连接 BLE 设备 | Android 12+ |
| `BLUETOOTH` / `BLUETOOTH_ADMIN` | 蓝牙操作 | Android 11 及以下 |
| `ACCESS_FINE_LOCATION` | BLE 扫描需要 | Android 11 及以下 |

## 协议

基于 [Pixl.js Web Bluetooth](https://pixl.amiibo.xyz) 的 BLE 通信协议移植，使用 Nordic UART Service (NUS) 进行数据传输。

## License

MIT
