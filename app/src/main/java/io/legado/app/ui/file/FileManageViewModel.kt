package io.legado.app.ui.file

import android.app.Application
import androidx.lifecycle.MutableLiveData
import io.legado.app.R
import io.legado.app.base.BaseViewModel
import io.legado.app.exception.NoStackTraceException
import io.legado.app.utils.toastOnUi
import java.io.File

class FileManageViewModel(application: Application) : BaseViewModel(application) {

    val rootDoc = context.getExternalFilesDir(null)?.parentFile
    var subDocs = mutableListOf<File>()
    val filesLiveData = MutableLiveData<List<File>>()

    val lastDir: File? get() = subDocs.lastOrNull() ?: rootDoc

    fun upFiles(parentFile: File?) {
        execute {
            parentFile ?: return@execute emptyList()
            if (parentFile == rootDoc) {
                parentFile.listFiles()?.sortedWith(
                    compareBy({ it.isFile }, { it.name })
                )
            } else {
                val list = arrayListOf(parentFile)
                parentFile.listFiles()?.sortedWith(
                    compareBy({ it.isFile }, { it.name })
                )?.let {
                    list.addAll(it)
                }
                list
            }
        }.onStart {
            filesLiveData.postValue(emptyList())
        }.onSuccess {
            filesLiveData.postValue(it ?: emptyList())
        }.onError {
            context.toastOnUi(it.localizedMessage)
        }
    }

    /** 删除文件（非递归，不加确认）。 */
    fun delFile(file: File) {
        execute {
            if (!file.exists()) return@execute
            if (file.isDirectory()) {
                // 后台执行前路径已变成目录，不能绕过目录确认直接递归删除
                throw NoStackTraceException(context.getString(R.string.wrong_format))
            }
            if (!deleteSingle(file)) throw NoStackTraceException("删除失败")
        }.onSuccess {
            upFiles(lastDir)
        }.onError {
            context.toastOnUi(it.localizedMessage)
        }
    }

    /** 后台统计文件夹内文件数量（子文件夹不计数，只数里面的文件）。 */
    fun countFiles(file: File, onResult: (Int) -> Unit) {
        execute {
            countFilesRecursive(file)
        }.onSuccess {
            onResult(it)
        }.onError {
            context.toastOnUi(it.localizedMessage)
        }
    }

    private fun countFilesRecursive(dir: File): Int {
        val children = dir.listFiles() ?: throw NoStackTraceException("无法读取目录")
        var count = 0
        children.forEach { child ->
            count += if (child.isFile) 1 else countFilesRecursive(child)
        }
        return count
    }

    /**
     * 空目录分支：清理空的子文件夹，文件（新增/占用项）保留在原处。
     */
    fun deleteIfEmptyFolder(file: File) {
        execute {
            if (!file.exists() || file.isFile) return@execute true
            removeEmptyDirs(file)
        }.onSuccess { allDeleted ->
            if (!allDeleted) context.toastOnUi(context.getString(R.string.delete_partial_failed))
            upFiles(lastDir)
        }.onError {
            context.toastOnUi(it.localizedMessage)
        }
    }

    /** 递归删除整个文件夹（确认后调用）；删不掉的占用项跳过保留，其余照常删除。 */
    fun deleteFolder(file: File) {
        execute {
            if (!file.exists()) return@execute true
            if (file.isFile) throw NoStackTraceException(context.getString(R.string.wrong_format))
            deleteRecursively(file)
        }.onSuccess { allDeleted ->
            if (!allDeleted) context.toastOnUi(context.getString(R.string.delete_partial_failed))
            upFiles(lastDir)
        }.onError {
            context.toastOnUi(it.localizedMessage)
        }
    }

    private fun deleteRecursively(dir: File): Boolean {
        if (dir.isFile) return deleteSingle(dir)
        val children = dir.listFiles() ?: return false
        var allDeleted = true
        children.forEach { child ->
            if (!deleteRecursively(child)) allDeleted = false
        }
        return deleteSingle(dir) && allDeleted
    }

    /** 递归清理空子文件夹；文件一律保留，目录为空时才删除。目录读取失败按错误上报。 */
    private fun removeEmptyDirs(dir: File): Boolean {
        if (dir.isFile) return true
        val children = dir.listFiles() ?: throw NoStackTraceException("无法读取目录")
        var allEmpty = true
        children.forEach { child ->
            if (child.isFile) allEmpty = false
            else if (!removeEmptyDirs(child)) allEmpty = false
        }
        return if (allEmpty) deleteSingle(dir) else false
    }

    private fun deleteSingle(file: File): Boolean = file.delete()

}
