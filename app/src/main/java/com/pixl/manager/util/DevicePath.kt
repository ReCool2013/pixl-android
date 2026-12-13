package com.pixl.manager.util

/**
 * 设备路径工具。
 *
 * Pixl.js 的 VFS 对路径有硬性限制（见 BleProtocol.pathValidation）：
 *  - 完整路径按 UTF-8 计算最多 63 字节；
 *  - 最后一段（文件名）最多 47 字节。
 *
 * 上传本地文件（尤其是整个文件夹）时，本地名字经常超过这个限制，
 * 这里负责按字节安全截断，而不是让上传直接失败。
 */
object DevicePath {

    const val MAX_PATH_BYTES = 63
    const val MAX_NAME_BYTES = 47

    /** 为后续每一级目录预留的最少字节（足够放下一个中文字符） */
    private const val MIN_SEGMENT_BYTES = 4

    /** 多级路径中为最后一段（文件名）预留的最少字节 */
    private const val MIN_TAIL_BYTES = 8

    /** 设备路径里不允许出现的字符（'/' 同时也是分隔符） */
    private val ILLEGAL_CHARS = charArrayOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')

    /** 计算字符串的 UTF-8 字节数 */
    fun byteLength(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    /**
     * 清洗一段名字：替换路径分隔符与非法字符，去掉控制字符和首尾空白。
     * 清洗后为空时返回 [UNNAMED]，避免产生空路径。
     */
    fun sanitize(name: String): String {
        val cleaned = buildString(name.length) {
            for (ch in name) {
                when {
                    ch in ILLEGAL_CHARS -> append('_')
                    ch.code < 0x20 || ch.code == 0x7f -> append('_')
                    else -> append(ch)
                }
            }
        }.trim()
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") UNNAMED else cleaned
    }

    /**
     * 按 UTF-8 字节数截断字符串，不会截断代理对（emoji 等）。
     * 返回的字符串不会超过 [maxBytes] 字节。
     */
    fun truncateUtf8(text: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        if (byteLength(text) <= maxBytes) return text
        val builder = StringBuilder()
        var used = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            val charCount = Character.charCount(codePoint)
            val piece = text.substring(index, index + charCount)
            val size = byteLength(piece)
            if (used + size > maxBytes) break
            builder.append(piece)
            used += size
            index += charCount
        }
        return builder.toString()
    }

    /**
     * 截断文件名，尽量保留扩展名（例如 "一个很长很长的名字.txt" -> "一个很.txt"）。
     */
    fun truncateFileName(name: String, maxBytes: Int): String {
        if (byteLength(name) <= maxBytes) return name
        val dot = name.lastIndexOf('.')
        val hasExtension = dot > 0 && name.length - dot <= 12
        if (!hasExtension) return truncateUtf8(name, maxBytes)
        val extension = name.substring(dot)
        val extensionBytes = byteLength(extension)
        if (extensionBytes >= maxBytes) return truncateUtf8(name, maxBytes)
        val stem = truncateUtf8(name.substring(0, dot), maxBytes - extensionBytes)
        return (if (stem.isEmpty()) "f" else stem) + extension
    }

    /** 拼接设备路径，自动处理结尾的 '/' */
    fun join(path: String, name: String): String =
        if (path.endsWith("/")) path + name else "$path/$name"

    /**
     * 把 [segments] 依次拼接到 [base] 之后，保证结果不超过 63 字节。
     * 后续层级会预留空间，所以嵌套很深时名字会被截得更短。
     *
     * @param tailReserve 预留给下一级（例如目录下要放的文件名）的字节数。
     *                    创建目录时传一个正数，避免目录名把整个路径占满导致子文件放不下。
     * @return 可以使用的设备路径；完全放不下时返回 null（调用方应跳过该文件）
     */
    fun fit(base: String, segments: List<String>, tailReserve: Int = 0): String? {
        if (segments.isEmpty()) return base
        var path = base
        segments.forEachIndexed { index, raw ->
            val segment = sanitize(raw)
            val remaining = segments.size - index - 1
            val reserve = if (remaining > 0) {
                remaining * MIN_SEGMENT_BYTES + MIN_TAIL_BYTES + tailReserve
            } else {
                tailReserve
            }
            val available = MAX_PATH_BYTES - byteLength(path) - 1 - reserve
            val budget = minOf(MAX_NAME_BYTES, available)
            if (budget <= 0) return null
            val name = if (index == segments.lastIndex) {
                truncateFileName(segment, budget)
            } else {
                truncateUtf8(segment, budget)
            }
            if (name.isEmpty()) return null
            path = join(path, name)
        }
        return path
    }

    /**
     * 为同名（截断后重名）文件生成带序号的路径，例如 "photo (2).jpg"。
     * 序号会优先保留，保证同批次文件不会互相覆盖。
     */
    fun fitWithSuffix(dirPath: String, name: String, suffix: Int): String? {
        val maxName = minOf(MAX_NAME_BYTES, MAX_PATH_BYTES - byteLength(dirPath) - 1)
        if (maxName <= 0) return null

        val safe = sanitize(name)
        val suffixText = " ($suffix)"
        val dot = safe.lastIndexOf('.')
        val hasExtension = dot > 0 && safe.length - dot <= 12
        val extension = if (hasExtension) safe.substring(dot) else ""
        val stem = if (hasExtension) safe.substring(0, dot) else safe

        val fixedBytes = byteLength(extension) + byteLength(suffixText)
        val stemBudget = maxName - fixedBytes
        if (stemBudget < 1) return null
        val stemPart = truncateUtf8(stem, stemBudget).ifEmpty { "f" }
        val finalName = stemPart + suffixText + extension
        if (byteLength(finalName) > MAX_NAME_BYTES) return null
        return join(dirPath, finalName)
    }

    private const val UNNAMED = "unnamed"
}
