package io.proroom.app.core

import android.system.Os
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/**
 * tar.gz packing/unpacking tuned for Android filesystems.
 *
 * The JDK/Android built-in tar is unavailable on most devices, and relying on a
 * guest-side tar would make backups impossible when the guest is broken. This
 * implementation preserves POSIX modes, symlinks, hardlinks and mtimes, which
 * matters for a bootable Linux rootfs.
 */
object Archive {

    private const val BUFFER = 128 * 1024

    fun tarGz(src: File, dest: File, onProgress: ((Long) -> Unit)? = null): Long {
        if (!src.isDirectory) throw IOException("source is not a directory: ${src.absolutePath}")
        dest.parentFile?.mkdirs()
        var written = 0L
        val root: Path = src.toPath()
        val hardlinks = HashMap<String, String>()

        FileOutputStream(dest).use { fos ->
            BufferedOutputStream(fos, BUFFER).use { bos ->
                GzipCompressorOutputStream(bos).use { gz ->
                    TarArchiveOutputStream(gz, "UTF-8").use { tar ->
                        tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                        tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
                        tar.setAddPaxHeadersForNonAsciiNames(true)

                        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                                if (dir == root) return FileVisitResult.CONTINUE
                                val rel = root.relativize(dir).toString().replace(File.separatorChar, '/')
                                val entry = TarArchiveEntry("$rel/")
                                entry.mode = modeOf(dir, true)
                                entry.modTime = mtimeOf(dir)
                                tar.putArchiveEntry(entry)
                                tar.closeArchiveEntry()
                                return FileVisitResult.CONTINUE
                            }

                            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                                val rel = root.relativize(file).toString().replace(File.separatorChar, '/')
                                if (attrs.isSymbolicLink) {
                                    val entry = TarArchiveEntry(rel, TarArchiveEntry.LF_SYMLINK)
                                    entry.linkName = Files.readSymbolicLink(file).toString()
                                    entry.mode = 0x1FF // 0777
                                    entry.modTime = mtimeOf(file)
                                    tar.putArchiveEntry(entry)
                                    tar.closeArchiveEntry()
                                    return FileVisitResult.CONTINUE
                                }
                                if (!attrs.isRegularFile) return FileVisitResult.CONTINUE

                                val linkKey = if (hardlinkCount(file) > 1) linkKeyOf(file) else null
                                if (linkKey != null) {
                                    val first = hardlinks[linkKey]
                                    if (first != null) {
                                        val entry = TarArchiveEntry(rel, TarArchiveEntry.LF_LINK)
                                        entry.linkName = first
                                        entry.mode = modeOf(file, false)
                                        entry.modTime = mtimeOf(file)
                                        tar.putArchiveEntry(entry)
                                        tar.closeArchiveEntry()
                                        return FileVisitResult.CONTINUE
                                    }
                                    hardlinks[linkKey] = rel
                                }

                                val entry = TarArchiveEntry(rel)
                                entry.size = attrs.size()
                                entry.mode = modeOf(file, false)
                                entry.modTime = mtimeOf(file)
                                tar.putArchiveEntry(entry)
                                FileInputStream(file.toFile()).use { fis ->
                                    val buf = ByteArray(BUFFER)
                                    while (true) {
                                        val n = fis.read(buf)
                                        if (n <= 0) break
                                        tar.write(buf, 0, n)
                                        written += n
                                        onProgress?.invoke(written)
                                    }
                                }
                                tar.closeArchiveEntry()
                                return FileVisitResult.CONTINUE
                            }

                            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                                FileVisitResult.CONTINUE
                        })
                        tar.finish()
                    }
                }
            }
        }
        return written
    }

    fun untarGz(archive: File, dest: File, onProgress: ((String, Int) -> Unit)? = null): Int {
        dest.mkdirs()
        val destCanonical = dest.canonicalPath
        var count = 0
        val dirModes = ArrayList<Pair<File, Int>>()

        GzipCompressorInputStream(BufferedInputStream(FileInputStream(archive), BUFFER), true).use { gz ->
            TarArchiveInputStream(gz, "UTF-8").use { tar ->
                while (true) {
                    val e = tar.nextEntry ?: break
                    val name = e.name.trimStart('/')
                    if (name.isEmpty() || name == ".") continue
                    if (name.contains("..${File.separator}") || name.contains("../")) {
                        throw IOException("unsafe path in archive: ${e.name}")
                    }
                    val out = File(dest, name)
                    val canon = out.canonicalPath
                    if (canon != destCanonical && !canon.startsWith(destCanonical + File.separator)) {
                        throw IOException("path escapes destination: ${e.name}")
                    }
                    when {
                        e.isDirectory -> {
                            out.mkdirs()
                            dirModes.add(out to e.mode)
                        }

                        e.isSymbolicLink -> {
                            out.parentFile?.mkdirs()
                            try {
                                Files.deleteIfExists(out.toPath())
                                Files.createSymbolicLink(out.toPath(), Paths.get(e.linkName))
                            } catch (_: Throwable) {
                                AppLog.w("Archive", "symlink skipped: ${e.name} -> ${e.linkName}")
                            }
                        }

                        e.isLink -> {
                            val src = File(dest, e.linkName.trimStart('/'))
                            out.parentFile?.mkdirs()
                            try {
                                Files.deleteIfExists(out.toPath())
                                Files.createLink(out.toPath(), src.toPath())
                                chmod(out, e.mode)
                            } catch (_: Throwable) {
                                try {
                                    src.copyTo(out, overwrite = true)
                                    chmod(out, e.mode)
                                } catch (_: Throwable) {
                                }
                            }
                        }

                        else -> {
                            out.parentFile?.mkdirs()
                            FileOutputStream(out).use { fos ->
                                BufferedOutputStream(fos, BUFFER).use { bos ->
                                    val buf = ByteArray(BUFFER)
                                    while (true) {
                                        val n = tar.read(buf)
                                        if (n <= 0) break
                                        bos.write(buf, 0, n)
                                    }
                                }
                            }
                            chmod(out, e.mode)
                            setMtime(out, e.modTime.time)
                        }
                    }
                    count++
                    if (count % 200 == 0) onProgress?.invoke(name, count)
                }
            }
        }

        // Directory modes are applied last (deepest first) so restrictive modes do
        // not block extraction of their own children.
        for ((dir, mode) in dirModes.sortedByDescending { it.first.absolutePath.length }) {
            if (mode and 0x1FF != 0) chmod(dir, mode)
            setMtime(dir, dir.lastModified())
        }
        return count
    }

    private fun chmod(file: File, mode: Int) {
        if (mode <= 0) return
        try {
            Os.chmod(file.absolutePath, mode and 0xFFF)
        } catch (_: Throwable) {
        }
    }

    private fun setMtime(file: File, millis: Long) {
        try {
            Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(millis))
        } catch (_: Throwable) {
        }
    }

    private fun modeOf(path: Path, isDir: Boolean): Int = try {
        (Files.getAttribute(path, "unix:mode") as Number).toInt() and 0xFFF
    } catch (_: Throwable) {
        if (isDir) 0x1ED else 0x1A4 // 0755 / 0644
    }

    private fun mtimeOf(path: Path): java.util.Date = try {
        java.util.Date(Files.getLastModifiedTime(path).toMillis())
    } catch (_: Throwable) {
        java.util.Date()
    }

    private fun linkKeyOf(path: Path): String? = try {
        val dev = Files.getAttribute(path, "unix:dev")
        val ino = Files.getAttribute(path, "unix:ino")
        "$dev:$ino"
    } catch (_: Throwable) {
        null
    }

    private fun hardlinkCount(path: Path): Int = try {
        (Files.getAttribute(path, "unix:nlink") as Number).toInt()
    } catch (_: Throwable) {
        1
    }
}
