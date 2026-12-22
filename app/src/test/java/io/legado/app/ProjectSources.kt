package io.legado.app

import java.io.File

internal object ProjectSources {

    private fun currentDirectory() = File(requireNotNull(System.getProperty("user.dir"))).absoluteFile

    /** 模块相对路径，优先从当前目录读取，兼容从仓库根目录启动的测试。 */
    fun app(path: String, from: File = currentDirectory()): String {
        val file = listOf(File(from, path), File(from, "app/$path")).firstOrNull { it.isFile }
        return requireNotNull(file) { "App file not found: $path (from $from)" }.readText()
    }

    /** 仓库相对路径，仅在最近的仓库根目录中查找，避免误读外层项目的同名文件。 */
    fun repo(path: String, from: File = currentDirectory()): String {
        val root = generateSequence(from.absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "app/src/main").isDirectory }
        requireNotNull(root) { "Repository root not found from $from" }
        val file = File(root, path)
        require(file.isFile) { "Project file not found: $file" }
        return file.readText()
    }
}
