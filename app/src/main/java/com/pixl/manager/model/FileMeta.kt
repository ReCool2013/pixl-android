package com.pixl.manager.model

/**
 * 文件元信息数据类
 */
data class FileMeta(
    var notes: String = "",
    var flags: FileFlags = FileFlags(),
    var amiibo: AmiiboData = AmiiboData()
)

data class FileFlags(
    var hide: Boolean = false,
    var readonly: Boolean = false
)

data class AmiiboData(
    var head: Long = 0,
    var tail: Long = 0
)
