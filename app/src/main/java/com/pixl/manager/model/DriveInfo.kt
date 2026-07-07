package com.pixl.manager.model

/**
 * 磁盘信息数据类
 */
data class DriveInfo(
    val status: Int,
    val label: String,
    val name: String,
    val totalSize: Long,
    val usedSize: Long
) {
    val displayName: String
        get() = "$label:/ [$name]"

    val sizeText: String
        get() = if (status == 0) {
            "${formatSize(usedSize)}/${formatSize(totalSize)}"
        } else {
            "(磁盘不可用[错误代码: $status])"
        }
}

fun formatSize(size: Long): String {
    return when {
        size < 1024 -> "$size B"
        size < 1048576 -> "${"%.2f".format(size / 1024.0)} KB"
        size < 1073741824 -> "${"%.2f".format(size / 1024.0 / 1024.0)} MB"
        else -> "${"%.2f".format(size / 1024.0 / 1024.0 / 1024.0)} GB"
    }
}
