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

    /** 递归删除整个文件夹（确认后调用）。 */
    fun deleteFolder(file: File) {
        execute {
            if (!file.exists()) return@execute
            if (file.isFile) throw NoStackTraceException(context.getString(R.string.wrong_format))
            if (!deleteRecursively(file)) throw NoStackTraceException("删除失败")
        }.onSuccess {
            upFiles(lastDir)
        }.onError {
            context.toastOnUi(it.localizedMessage)
        }
    }

    private fun deleteRecursively(file: File): Boolean {
        if (file.isFile) return deleteSingle(file)
        val children = file.listFiles() ?: return false
        children.forEach { child ->
            if (!deleteRecursively(child)) return false
        }
        return deleteSingle(file)
    }

    private fun deleteSingle(file: File): Boolean {
        if (file.delete()) return true
        // EBUSY 兜底：先重命名再删除
        val to = File(file.absolutePath + System.currentTimeMillis())
        file.renameTo(to)
        return to.delete()
    }

}
