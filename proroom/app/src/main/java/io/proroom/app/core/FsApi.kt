package io.proroom.app.core

import android.content.Context
import android.system.Os
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale

/**
 * Filesystem access scoped to a guest rootfs.
 *
 * Every path is canonicalised before use so a symlink inside the guest cannot
 * be used to reach the app's private data or the host filesystem.
 */
class FsApi(private val ctx: Context) {

    private val proroot = Proroot(ctx)

    fun resolve(system: String, guestPath: String): File {
        val root = proroot.systemDir(system)
        if (!root.isDirectory) throw IOException("system '$system' is not installed")
        val raw = guestPath.trim()
        val rel = raw.removePrefix("/")
        val f = File(root, rel)
        val rootCanon = root.canonicalPath
        val canon = f.canonicalPath
        if (canon != rootCanon && !canon.startsWith(rootCanon + File.separator)) {
            throw IOException("path escapes system root: $guestPath")
        }
        return f
    }

    fun stat(system: String, path: String): JSONObject {
        val f = resolve(system, path)
        return describe(system, f)
    }

    fun list(system: String, path: String, showHidden: Boolean = true, limit: Int = 500): JSONObject {
        val f = resolve(system, path)
        if (!f.exists()) throw IOException("no such file or directory: $path")
        if (!f.isDirectory) throw IOException("not a directory: $path")
        val all = f.listFiles() ?: emptyArray()
        val visible = all.filter { showHidden || !it.name.startsWith(".") }
        val children = visible
            .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase(Locale.US) }))
            .take(limit.coerceIn(1, 5000))
        val arr = JSONArray()
        children.forEach { c -> arr.put(describe(system, c)) }
        return JSONObject().apply {
            put("path", path)
            put("count", arr.length())
            put("total", visible.size)
            put("truncated", visible.size > arr.length())
            put("entries", arr)
        }
    }

    private fun describe(system: String, f: File): JSONObject {
        val root = proroot.systemDir(system).absolutePath
        val guest = f.absolutePath.removePrefix(root).ifEmpty { "/" }
        val isLink = try {
            Files.isSymbolicLink(f.toPath())
        } catch (_: Throwable) {
            false
        }
        val isDir = !isLink && f.isDirectory
        val mode = try {
            val m = (Files.getAttribute(f.toPath(), "unix:mode", LinkOption.NOFOLLOW_LINKS) as Number).toInt()
            String.format(Locale.US, "%04o", m and 0xFFF)
        } catch (_: Throwable) {
            null
        }
        val size = if (!isLink && f.isFile) f.length() else 0L
        val mtime = try {
            Files.getLastModifiedTime(f.toPath(), LinkOption.NOFOLLOW_LINKS).toMillis()
        } catch (_: Throwable) {
            f.lastModified()
        }

        return JSONObject().apply {
            put("name", if (guest == "/") "/" else f.name)
            put("path", guest)
            put("type", if (isLink) "symlink" else if (isDir) "dir" else "file")
            put("size", size)
            put("mode", mode ?: JSONObject.NULL)
            put("mtime", mtime)
            put("readable", f.canRead())
            put("writable", f.canWrite())
            put("executable", f.canExecute())
            if (isLink) {
                put("link_target", try {
                    Files.readSymbolicLink(f.toPath()).toString()
                } catch (_: Throwable) {
                    ""
                })
            }
        }
    }

    fun readText(system: String, path: String, maxBytes: Long = 4L * 1024 * 1024): String {
        val f = resolve(system, path)
        if (!f.isFile) throw IOException("not a file: $path")
        if (f.length() > maxBytes) {
            throw IOException("file is ${RootfsManager.human(f.length())}, larger than the ${RootfsManager.human(maxBytes)} limit; use proroom_exec with head/tail instead")
        }
        return f.readText()
    }

    fun readBytes(system: String, path: String, maxBytes: Long = 4L * 1024 * 1024): ByteArray {
        val f = resolve(system, path)
        if (!f.isFile) throw IOException("not a file: $path")
        if (f.length() > maxBytes) throw IOException("file too large: ${RootfsManager.human(f.length())}")
        return f.readBytes()
    }

    fun writeText(system: String, path: String, content: String, mode: Int? = null): Long {
        val f = resolve(system, path)
        if (f.isDirectory) throw IOException("path is a directory: $path")
        f.parentFile?.mkdirs()
        f.writeText(content)
        mode?.let { chmod(f, it) }
        return content.toByteArray().size.toLong()
    }

    fun writeBytes(system: String, path: String, data: ByteArray, mode: Int? = null): Long {
        val f = resolve(system, path)
        if (f.isDirectory) throw IOException("path is a directory: $path")
        f.parentFile?.mkdirs()
        f.writeBytes(data)
        mode?.let { chmod(f, it) }
        return data.size.toLong()
    }

    fun mkdir(system: String, path: String, mode: Int? = null): Boolean {
        val f = resolve(system, path)
        val ok = f.mkdirs()
        mode?.let { chmod(f, it) }
        return ok
    }

    fun delete(system: String, path: String, recursive: Boolean = false): Boolean {
        val f = resolve(system, path)
        if (!f.exists() && !Files.isSymbolicLink(f.toPath())) throw IOException("no such file or directory: $path")
        if (f.canonicalPath == proroot.systemDir(system).canonicalPath) {
            throw IOException("refusing to delete the system root; use proroom_delete_system instead")
        }
        if (f.isDirectory && !recursive) {
            val empty = f.list()?.isEmpty() ?: true
            if (!empty) throw IOException("directory is not empty: $path (pass recursive=true)")
        }
        if (Files.isSymbolicLink(f.toPath())) return Files.deleteIfExists(f.toPath())
        return f.deleteRecursively()
    }

    fun move(system: String, from: String, to: String): Boolean {
        val src = resolve(system, from)
        val dst = resolve(system, to)
        if (!src.exists()) throw IOException("no such file: $from")
        if (dst.exists()) throw IOException("destination already exists: $to")
        dst.parentFile?.mkdirs()
        if (src.renameTo(dst)) return true
        // Fall back to copy + delete when rename crosses mount points.
        src.copyRecursively(dst, overwrite = false)
        return src.deleteRecursively()
    }

    fun copy(system: String, from: String, to: String, overwrite: Boolean = false): Boolean {
        val src = resolve(system, from)
        val dst = resolve(system, to)
        if (!src.exists()) throw IOException("no such file: $from")
        if (dst.exists() && !overwrite) throw IOException("destination already exists: $to")
        dst.parentFile?.mkdirs()
        src.copyRecursively(dst, overwrite = overwrite)
        return true
    }

    fun chmod(system: String, path: String, mode: Int): Boolean {
        val f = resolve(system, path)
        chmod(f, mode)
        return true
    }

    private fun chmod(f: File, mode: Int) {
        try {
            Os.chmod(f.absolutePath, mode and 0xFFF)
        } catch (t: Throwable) {
            throw IOException("chmod failed: ${t.message}")
        }
    }
}
