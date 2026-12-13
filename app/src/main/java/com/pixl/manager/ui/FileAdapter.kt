package com.pixl.manager.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.pixl.manager.R
import com.pixl.manager.model.FileInfo
import com.pixl.manager.model.formatSize

class FileAdapter(
    private val onItemClick: (FileInfo, Int) -> Unit,
    private val onItemLongClick: (FileInfo, Int) -> Unit,
    private val onSelectionChanged: (Int) -> Unit = {}  // 选中数量变化回调
) : RecyclerView.Adapter<FileAdapter.FileViewHolder>() {

    private val files = mutableListOf<FileInfo>()
    private var expandedPos = -1
    var selectionMode = false
        private set
    // 使用文件名作为稳定标识，避免列表刷新后 position 错位导致误删
    private val selectedFiles = mutableSetOf<String>()

    fun submitList(newFiles: List<FileInfo>) {
        files.clear()
        files.addAll(newFiles)
        expandedPos = -1
        selectedFiles.clear()
        selectionMode = false
        notifyDataSetChanged()
    }

    fun toggleSelection(pos: Int) {
        if (pos < 0 || pos >= files.size) return
        val name = files[pos].name
        if (selectedFiles.contains(name)) {
            selectedFiles.remove(name)
        } else {
            selectedFiles.add(name)
        }
        notifyItemChanged(pos)
        onSelectionChanged(selectedFiles.size)
    }

    fun enterSelectionMode() {
        selectionMode = true
        selectedFiles.clear()
        notifyDataSetChanged()
    }

    fun exitSelectionMode() {
        selectionMode = false
        selectedFiles.clear()
        notifyDataSetChanged()
        onSelectionChanged(0)
    }

    fun getSelectedFiles(): List<FileInfo> {
        return selectedFiles.mapNotNull { name -> files.find { it.name == name } }
    }

    fun getSelectedCount(): Int = selectedFiles.size

    /** 可被选中的条目数量（磁盘不可选） */
    fun getSelectableCount(): Int = files.count { !it.isDrive }

    /** 全选当前目录下所有可选条目 */
    fun selectAll() {
        val selectable = files.filter { !it.isDrive }
        if (selectable.isEmpty()) return
        selectedFiles.clear()
        selectable.forEach { selectedFiles.add(it.name) }
        notifyDataSetChanged()
        onSelectionChanged(selectedFiles.size)
    }

    /** 清空所有选择 */
    fun clearSelection() {
        if (selectedFiles.isEmpty()) return
        selectedFiles.clear()
        notifyDataSetChanged()
        onSelectionChanged(0)
    }

    fun toggleExpand(pos: Int) {
        val oldExpanded = expandedPos
        expandedPos = if (expandedPos == pos) -1 else pos
        if (oldExpanded >= 0) notifyItemChanged(oldExpanded)
        if (expandedPos >= 0) notifyItemChanged(expandedPos)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FileViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_file, parent, false)
        return FileViewHolder(view)
    }

    override fun onBindViewHolder(holder: FileViewHolder, position: Int) {
        val file = files[position]
        holder.bind(file, position)
    }

    override fun getItemCount(): Int = files.size

    inner class FileViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val checkBox: CheckBox = itemView.findViewById(R.id.checkBox)
        private val fileIcon: TextView = itemView.findViewById(R.id.fileIcon)
        private val fileName: TextView = itemView.findViewById(R.id.fileName)
        private val fileSize: TextView = itemView.findViewById(R.id.fileSize)
        private val notesText: TextView = itemView.findViewById(R.id.notesText)
        private val actionMenu: View = itemView.findViewById(R.id.actionMenu)
        private val actionShare: TextView = itemView.findViewById(R.id.actionShare)
        private val actionRename: TextView = itemView.findViewById(R.id.actionRename)
        private val actionProps: TextView = itemView.findViewById(R.id.actionProps)
        private val actionDelete: TextView = itemView.findViewById(R.id.actionDelete)
        private val actionFormat: TextView = itemView.findViewById(R.id.actionFormat)

        fun bind(file: FileInfo, position: Int) {
            // 图标
            fileIcon.text = if (file.isDirectory) "📁" else "📄"

            // 名称
            fileName.text = file.name

            // 大小
            fileSize.text = when {
                file.isDrive -> file.extra  // 磁盘显示大小信息
                file.isDirectory -> ""
                else -> formatSize(file.size)
            }

            // 备注标记
            if (file.meta.notes.isNotEmpty()) {
                notesText.visibility = View.VISIBLE
                notesText.text = "📝 ${file.meta.notes}"
            } else {
                notesText.visibility = View.GONE
            }

            // 选择框 - 磁盘不显示
            if (file.isDrive) {
                checkBox.visibility = View.GONE
            } else {
                checkBox.visibility = View.VISIBLE
                checkBox.isChecked = selectedFiles.contains(file.name)
                checkBox.setOnClickListener {
                    toggleSelection(position)
                }
            }

            // 展开操作菜单
            if (expandedPos == position && !selectionMode) {
                actionMenu.visibility = View.VISIBLE
                if (file.isDrive) {
                    // 磁盘: 只显示格式化
                    actionShare.visibility = View.GONE
                    actionFormat.visibility = View.VISIBLE
                    actionRename.visibility = View.GONE
                    actionProps.visibility = View.GONE
                    actionDelete.visibility = View.GONE
                } else if (file.isDirectory) {
                    // 文件夹: 重命名、删除
                    actionShare.visibility = View.GONE
                    actionFormat.visibility = View.GONE
                    actionRename.visibility = View.VISIBLE
                    actionProps.visibility = View.GONE
                    actionDelete.visibility = View.VISIBLE
                } else {
                    // 普通文件: 分享、重命名、属性、删除
                    actionShare.visibility = View.VISIBLE
                    actionFormat.visibility = View.GONE
                    actionRename.visibility = View.VISIBLE
                    actionProps.visibility = View.VISIBLE
                    actionDelete.visibility = View.VISIBLE
                }
            } else {
                actionMenu.visibility = View.GONE
            }

            // 点击事件
            itemView.setOnClickListener {
                if (selectedFiles.isNotEmpty()) {
                    // 有选中项时，点击也切换选中
                    toggleSelection(position)
                } else {
                    onItemClick(file, position)
                }
            }

            itemView.setOnLongClickListener {
                // 长按显示操作菜单
                onItemLongClick(file, position)
                true
            }

            // 操作菜单点击
            actionShare.setOnClickListener { onItemClick(file, ACTION_SHARE) }
            actionRename.setOnClickListener { onItemClick(file, ACTION_RENAME) }
            actionProps.setOnClickListener { onItemClick(file, ACTION_PROPS) }
            actionDelete.setOnClickListener { onItemClick(file, ACTION_DELETE) }
            actionFormat.setOnClickListener { onItemClick(file, ACTION_FORMAT) }
        }
    }

    companion object {
        const val ACTION_SHARE = 100
        const val ACTION_RENAME = 101
        const val ACTION_PROPS = 102
        const val ACTION_DELETE = 103
        const val ACTION_FORMAT = 104
    }
}
