package com.pixl.manager.util

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log

/**
 * 通过 SAF（ACTION_OPEN_DOCUMENT_TREE）遍历用户选择的本地文件夹。
 *
 * 只使用 [DocumentsContract]，不引入额外依赖，返回相对目录结构和文件列表，
 * 交给 [UploadPlanner] 换算成设备路径。
 */
object DocumentTreeScanner {

    private const val TAG = "DocumentTreeScanner"

    /** 防止异常目录结构（超多子目录）导致扫描卡死 */
    private const val MAX_DIRECTORIES = 2000
    private const val MAX_FILES = 2000

    private val PROJECTION = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE
    )

    /** 本地文件：uri 用于读取内容，relativeDirs 是相对所选文件夹的层级 */
    data class LocalFile(
        val uri: Uri,
        val relativeDirs: List<String>,
        val name: String,
        val size: Long
    )

    /**
     * @param rootName     所选文件夹的显示名（会成为设备上的顶层文件夹名）
     * @param directories  所有子目录（相对所选文件夹），父目录一定排在子目录之前
     * @param files        所有文件
     */
    data class Result(
        val rootName: String,
        val directories: List<List<String>>,
        val files: List<LocalFile>
    )

    fun scan(resolver: ContentResolver, treeUri: Uri): Result? {
        val rootId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (e: Exception) {
            Log.e(TAG, "无法解析文件夹 URI: $treeUri", e)
            return null
        }

        val rootName = queryDisplayName(resolver, treeUri, rootId)
            ?.takeIf { it.isNotBlank() }
            ?: "upload"

        val directories = mutableListOf<List<String>>()
        val files = mutableListOf<LocalFile>()

        // 深度优先遍历：父目录先入列，子目录后处理
        val stack = ArrayDeque<Pair<String, List<String>>>()
        stack.addLast(rootId to emptyList())

        while (stack.isNotEmpty()) {
            val (documentId, relativeDirs) = stack.removeLast()
            if (directories.size >= MAX_DIRECTORIES || files.size >= MAX_FILES) {
                Log.w(TAG, "所选文件夹内容过多，已停止扫描（目录 ${directories.size}，文件 ${files.size}）")
                break
            }

            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
            val cursor = try {
                resolver.query(childrenUri, PROJECTION, null, null, null)
            } catch (e: Exception) {
                Log.e(TAG, "读取目录失败: $documentId", e)
                null
            } ?: continue

            cursor.use { c ->
                while (c.moveToNext() && files.size < MAX_FILES) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1)?.takeIf { it.isNotBlank() } ?: continue
                    val mimeType = c.getString(2) ?: ""
                    val size = c.getLong(3)

                    if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                        val childDirs = relativeDirs + name
                        directories.add(childDirs)
                        stack.addLast(id to childDirs)
                    } else {
                        files.add(
                            LocalFile(
                                uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id),
                                relativeDirs = relativeDirs,
                                name = name,
                                size = size
                            )
                        )
                    }
                }
            }
        }

        Log.i(TAG, "扫描完成: root=$rootName, 目录=${directories.size}, 文件=${files.size}")
        return Result(rootName, directories, files)
    }

    private fun queryDisplayName(resolver: ContentResolver, treeUri: Uri, documentId: String): String? {
        val documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
        return try {
            resolver.query(
                documentUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (e: Exception) {
            Log.w(TAG, "读取文件夹名称失败: $documentId", e)
            null
        }
    }
}
