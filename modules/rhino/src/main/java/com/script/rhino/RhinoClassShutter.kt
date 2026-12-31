/*
 * Copyright (c) 2005, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */
package com.script.rhino

import android.os.Build
import org.htmlunit.corejs.javascript.ClassShutter
import org.htmlunit.corejs.javascript.Context
import org.htmlunit.corejs.javascript.Scriptable
import org.htmlunit.corejs.javascript.VarScope
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.lang.reflect.Member
import java.nio.file.FileSystem
import java.nio.file.Path
import java.util.Collections

/**
 * This class prevents script access to certain sensitive classes.
 * Note that this class checks over and above SecurityManager. i.e., although
 * a SecurityManager would pass, class shutter may still prevent access.
 *
 * @author A. Sundararajan
 * @since 1.6
 */
object RhinoClassShutter : ClassShutter {

    private val protectedClassNamesMatcher by lazy {
        // Avoid a large vararg array when initializing the matcher on Android 6 (minified release).
        buildList {
            add("java.lang.Class")
            add("java.lang.ClassLoader")
            add("java.net.URLClassLoader")
            add("java.lang.Runtime")
            add("java.lang.ProcessBuilder")
            add("java.lang.ProcessImpl")
            add("java.lang.UNIXProcess")
            add("java.io.File")
            add("java.io.FileDescriptor")
            add("java.io.FileInputStream")
            add("java.io.FileOutputStream")
            add("java.io.PrintStream")
            add("java.io.FileReader")
            add("java.io.FileWriter")
            add("java.io.PrintWriter")
            add("java.io.UnixFileSystem")
            add("java.io.RandomAccessFile")
            add("java.io.ObjectInputStream")
            add("java.io.ObjectOutputStream")
            add("java.security.AccessController")
            add("java.nio.file.Paths")
            add("java.nio.file.Files")
            add("java.nio.file.FileSystems")
            add("java.util.Formatter")
            add("sun.misc.Unsafe")
            add("android.content.Intent")
            add("android.provider.Settings")
            add("android.app.ActivityThread")
            add("android.app.AppGlobals")
            add("android.os.Looper")
            add("android.os.Process")
            add("android.os.FileUtils")

            add("cn.hutool.core.lang.JarClassLoader")
            add("cn.hutool.core.lang.Singleton")
            add("cn.hutool.core.util.RuntimeUtil")
            add("cn.hutool.core.util.ClassLoaderUtil")
            add("cn.hutool.core.util.ReflectUtil")
            add("cn.hutool.core.util.SerializeUtil")
            add("cn.hutool.core.util.ClassUtil")
            add("org.htmlunit.corejs.javascript.DefiningClassLoader")
            add("io.legado.app.data.AppDatabase")
            add("io.legado.app.data.AppDatabase_Impl")
            add("io.legado.app.data.AppDatabaseKt")
            add("io.legado.app.utils.ContextExtensionsKt")
            add("androidx.core.content.FileProvider")
            add("splitties.init.AppCtxKt")
            add("okio.JvmSystemFileSystem")
            add("okio.JvmFileHandle")
            add("okio.NioSystemFileSystem")
            add("okio.NioFileSystemFileHandle")
            add("okio.Path")

            add("android.system")
            add("android.database")
            add("androidx.sqlite.db")
            add("androidx.room")
            add("cn.hutool.core.io")
            add("cn.hutool.core.bean")
            add("cn.hutool.core.lang.reflect")
            add("dalvik.system")
            add("java.nio.file")
            add("java.lang.reflect")
            add("java.lang.invoke")
            add("io.legado.app.data.dao")
            add("com.dylibso.chicory")
            add("com.script")
            add("org.mozilla")
            add("sun")
            add("libcore")
        }.let { ClassNameMatcher(it) }
    }

    private val systemClassProtectedName by lazy {
        Collections.unmodifiableSet(hashSetOf("load", "loadLibrary", "exit"))
    }

    private val protectedClasses by lazy {
        arrayOf(
            ClassLoader::class.java,
            Class::class.java,
            Member::class.java,
            Context::class.java,
            ObjectInputStream::class.java,
            ObjectOutputStream::class.java,
            okio.FileSystem::class.java,
            okio.FileHandle::class.java,
            okio.Path::class.java,
            android.content.Context::class.java,
        ) + if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            arrayOf(FileSystem::class.java, Path::class.java)
        } else {
            emptyArray()
        }
    }

    fun visibleToScripts(obj: Any): Boolean {
        when (obj) {
            is ClassLoader,
            is Class<*>,
            is Member,
            is Context,
            is ObjectInputStream,
            is ObjectOutputStream,
            is okio.FileSystem,
            is okio.FileHandle,
            is okio.Path,
            is android.content.Context -> return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            when (obj) {
                is FileSystem,
                is Path -> return false
            }
        }
        return visibleToScripts(obj.javaClass.name)
    }

    fun visibleToScripts(clazz: Class<*>): Boolean {
        protectedClasses.forEach {
            if (it.isAssignableFrom(clazz)) {
                return false
            }
        }
        return true
    }

    fun wrapJavaClass(scope: VarScope, javaClass: Class<*>): Scriptable {
        return when (javaClass) {
            System::class.java -> {
                ProtectedNativeJavaClass(scope, javaClass, systemClassProtectedName)
            }

            else -> ProtectedNativeJavaClass(scope, javaClass)
        }
    }

    override fun visibleToScripts(fullClassName: String): Boolean {
        return !protectedClassNamesMatcher.match(fullClassName)
    }

}
