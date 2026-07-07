package com.pixl.manager.model

/**
 * 文件信息数据类
 */
data class FileInfo(
    val name: String,
    val size: Long,
    val type: Int,       // -1 = drive, 0 = regular file, 1 = directory
    val meta: FileMeta = FileMeta(),
    val extra: String = ""   // 额外信息，磁盘用于存储大小文本
) {
    val isDrive: Boolean
        get() = type == -1

    val isDirectory: Boolean
        get() = type != 0 && type != -1

    val sizeText: String
        get() = if (isDirectory) "" else formatSize(size)
}
