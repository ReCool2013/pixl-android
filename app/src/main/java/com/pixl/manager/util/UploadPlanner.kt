package com.pixl.manager.util

import android.net.Uri

/**
 * 上传计划：把本地选择（多选文件 / 整个文件夹）换算成 Pixl.js 设备上的目标路径。
 *
 * 这里只做纯计算（不访问 ContentResolver、不发 BLE 命令），方便在 UI 线程快速完成，
 * 也方便单独验证路径截断逻辑。
 *
 * 规则：
 *  - 上传文件夹时，所选文件夹本身会成为当前设备目录下的一个子文件夹；
 *  - 路径超过设备限制时按字节截断；
 *  - 截断后同批次重名的文件自动加序号，避免互相覆盖；
 *  - 完全放不下的文件记录到 [Plan.skipped] 并报告给用户。
 */
object UploadPlanner {

    /** 待上传的本地文件 */
    data class SourceFile(
        val uri: Uri,
        val relativeDirs: List<String>,
        val name: String,
        val size: Long
    )

    /** 计划中的文件：devicePath 已保证不会超过设备路径限制 */
    data class PlannedFile(
        val uri: Uri,
        val devicePath: String,
        val displayName: String,
        val size: Long
    )

    data class Plan(
        val folders: List<String>,
        val files: List<PlannedFile>,
        val skipped: List<String>
    )

    /**
     * @param baseDir     当前设备目录，例如 "C:/photos"
     * @param rootFolder  上传文件夹时的顶层文件夹名；多文件上传传 null
     * @param directories 文件夹内的子目录（相对所选文件夹）
     * @param files       所有待上传文件
     */
    fun plan(
        baseDir: String,
        rootFolder: String?,
        directories: List<List<String>>,
        files: List<SourceFile>
    ): Plan {
        val prefix = if (rootFolder != null) listOf(rootFolder) else emptyList()

        // ---------- 1. 分配目录路径（父目录必须先算出来） ----------
        val dirPaths = HashMap<String, String?>()
        dirPaths[keyOf(emptyList())] = baseDir

        val allDirs = ArrayList<List<String>>()
        if (rootFolder != null) allDirs.add(listOf(rootFolder))
        for (dir in directories) allDirs.add(prefix + dir)

        val orderedDirs = allDirs.distinctBy { keyOf(it) }.sortedBy { it.size }
        for (dir in orderedDirs) {
            val key = keyOf(dir)
            if (dirPaths.containsKey(key)) continue
            val parentPath = dirPaths[keyOf(dir.dropLast(1))]
            // 目录路径要留一点空间，避免目录名把 63 字节占满、子文件放不下
            dirPaths[key] = if (parentPath == null) {
                null
            } else {
                DevicePath.fit(parentPath, listOf(dir.last()), tailReserve = 8)
            }
        }

        // 按层级顺序输出要创建的目录，父目录在前
        val folders = ArrayList<String>()
        val seenFolders = HashSet<String>()
        for (dir in orderedDirs) {
            val path = dirPaths[keyOf(dir)] ?: continue
            if (seenFolders.add(path)) folders.add(path)
        }

        // ---------- 2. 分配文件路径 ----------
        val plannedFiles = ArrayList<PlannedFile>(files.size)
        val skipped = ArrayList<String>()
        val usedPaths = HashSet<String>()

        for (file in files) {
            val dirPath = dirPaths[keyOf(prefix + file.relativeDirs)]
            if (dirPath == null) {
                skipped.add(file.name)
                continue
            }

            var devicePath = DevicePath.fit(dirPath, listOf(file.name))
            if (devicePath == null) {
                skipped.add(file.name)
                continue
            }

            // 截断后可能和本批次里另一个文件重名，加序号避免覆盖
            if (usedPaths.contains(devicePath)) {
                var suffix = 2
                var replacement: String? = null
                while (suffix <= 999) {
                    val candidate = DevicePath.fitWithSuffix(dirPath, file.name, suffix)
                    if (candidate != null && !usedPaths.contains(candidate)) {
                        replacement = candidate
                        break
                    }
                    suffix++
                }
                devicePath = replacement
            }

            if (devicePath == null) {
                skipped.add(file.name)
                continue
            }

            usedPaths.add(devicePath)
            plannedFiles.add(
                PlannedFile(
                    uri = file.uri,
                    devicePath = devicePath,
                    displayName = devicePath.substringAfterLast('/'),
                    size = file.size
                )
            )
        }

        return Plan(folders = folders, files = plannedFiles, skipped = skipped)
    }

    /** 用不可能出现在文件名里的分隔符拼接相对目录，作为 Map 的 key */
    private fun keyOf(dirs: List<String>): String = dirs.joinToString("\u0001")
}
