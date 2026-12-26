package io.legado.app.ui.file

import android.app.Application
import androidx.lifecycle.MutableLiveData
import io.legado.app.base.BaseViewModel
import io.legado.app.utils.FileUtils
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

    /** 删除文件（不加确认）。 */
    fun delFile(file: File) {
        execute {
            FileUtils.delete(file, true)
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
        val children = dir.listFiles() ?: return 0
        var count = 0
        children.forEach { child ->
            count += if (child.isFile) 1 else countFilesRecursive(child)
        }
        return count
    }

    /** 递归删除整个文件夹。 */
    fun deleteFolder(file: File) {
        execute {
            FileUtils.delete(file, true)
        }.onSuccess {
            upFiles(lastDir)
        }.onError {
            context.toastOnUi(it.localizedMessage)
        }
    }

}