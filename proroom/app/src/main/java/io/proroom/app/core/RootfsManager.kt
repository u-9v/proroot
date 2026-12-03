package io.proroom.app.core

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

data class InstallProgress(
    val system: String,
    val phase: String,       // resolving | downloading | extracting | configuring | verifying | done | failed
    val message: String,
    val bytesDone: Long = 0,
    val bytesTotal: Long = -1,
    val percent: Int = 0,
    val startedAt: Long = System.currentTimeMillis(),
    val error: String? = null
)

/**
 * Installs, removes and validates guest root filesystems.
 */
class RootfsManager(private val ctx: Context) {

    private val proroot = Proroot(ctx)
    private val cancelFlag = AtomicBoolean(false)

    @Volatile
    var progress: InstallProgress? = null
        private set

    fun presets(): Map<String, String> = Proroot.PRESETS

    fun systemExists(name: String): Boolean = proroot.exists(name)

    fun listSystems() = proroot.listSystems()

    fun validateName(name: String): String {
        val n = name.trim()
        if (n.isEmpty()) throw IllegalArgumentException("system name must not be empty")
        if (!n.matches(Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,31}$"))) {
            throw IllegalArgumentException("invalid system name '$n' (allowed: letters, digits, . _ -, max 32 chars)")
        }
        return n
    }

    /**
     * Install a system.
     * @param source either a preset name (ubuntu, ubuntu22) or a direct http(s) URL
     * @param localArchive optional already-downloaded tar.gz (skips the network)
     */
    fun install(
        name: String,
        source: String,
        localArchive: File? = null,
        onUpdate: (InstallProgress) -> Unit = {}
    ): SystemInfo {
        val sys = validateName(name)
        val target = proroot.systemDir(sys)
        if (proroot.exists(sys)) {
            throw IOException("system '$sys' already exists; delete it first or choose another name")
        }
        cancelFlag.set(false)

        fun report(p: InstallProgress) {
            progress = p
            ProgressCenter.update("${p.phase}: ${p.message}", p.percent)
            onUpdate(p)
        }

        val started = System.currentTimeMillis()
        ProgressCenter.begin("install", sys, "preparing source")
        report(InstallProgress(sys, "resolving", "preparing source", startedAt = started))

        var archive: File? = localArchive
        var downloaded = false
        try {
            if (archive == null) {
                val candidates = resolveCandidates(source)
                var lastError: Throwable? = null
                for ((index, url) in candidates.withIndex()) {
                    val fileName = url.substringAfterLast('/').ifBlank { "$sys.tar.gz" }
                    val target = File(proroot.downloadsDir, fileName)
                    if (target.isFile && target.length() > 0L && index > 0) {
                        // A previous mirror already produced a partial file; start clean.
                        target.delete()
                    }
                    report(InstallProgress(sys, "downloading", "downloading $url", 0, -1, 0, started))
                    try {
                        download(url, target) { done, total ->
                            val pct = if (total > 0) ((done * 100) / total).toInt() else 0
                            report(
                                InstallProgress(
                                    sys, "downloading",
                                    "downloading ${human(done)}" + if (total > 0) " / ${human(total)}" else "",
                                    done, total, pct, started
                                )
                            )
                        }
                        archive = target
                        lastError = null
                        break
                    } catch (t: Throwable) {
                        lastError = t
                        target.delete()
                        AppLog.w("Rootfs", "mirror failed ($url): ${t.message}")
                    }
                }
                if (archive == null) {
                    throw IOException("all mirrors failed: ${lastError?.message}", lastError)
                }
                downloaded = true
            } else if (!archive.isFile || archive.length() < 1024) {
                throw IOException("archive not found or too small: ${archive.absolutePath}")
            }

            if (cancelFlag.get()) throw IOException("install cancelled")
            verifyGzip(archive)

            val tmp = File(proroot.rootfsRoot, ".tmp-$sys")
            tmp.deleteRecursively()
            tmp.mkdirs()
            report(InstallProgress(sys, "extracting", "extracting ${human(archive.length())} archive", 0, -1, 0, started))
            var lastReport = 0L
            val entries = Archive.untarGz(archive, tmp) { entry, count ->
                val now = System.currentTimeMillis()
                if (now - lastReport > 700) {
                    lastReport = now
                    report(InstallProgress(sys, "extracting", "extracted $count entries (${entry.take(60)})", 0, -1, 0, started))
                }
            }
            if (!File(tmp, "bin/sh").exists()) {
                tmp.deleteRecursively()
                throw IOException("archive does not look like a Linux rootfs (no /bin/sh)")
            }

            report(InstallProgress(sys, "configuring", "applying device specific configuration", 0, -1, 0, started))
            applyDefaults(tmp)
            if (target.exists()) target.deleteRecursively()
            if (!tmp.renameTo(target)) {
                // Same volume, so this should work; fall back to a move loop.
                target.mkdirs()
                tmp.copyRecursively(target, overwrite = true)
                tmp.deleteRecursively()
            }

            report(InstallProgress(sys, "verifying", "running smoke test", 0, -1, 0, started))
            val smoke = proroot.runOnce(sys, "echo proroom-ok", 30_000)
            val ok = smoke.output.contains("proroom-ok")
            if (!ok) {
                AppLog.w("Rootfs", "smoke test failed: ${smoke.output.take(300)}")
            }

            report(InstallProgress(sys, "done", "installed $entries entries", 0, -1, 100, started))
            ProgressCenter.end()
            if (downloaded) archive.delete()
            proroot.invalidateCache()
            return proroot.listSystems().firstOrNull { it.name == sys } ?: throw IOException("install finished but system is missing")
        } catch (t: Throwable) {
            File(proroot.rootfsRoot, ".tmp-$sys").deleteRecursively()
            report(InstallProgress(sys, "failed", "install failed", 0, -1, 0, started, t.message ?: t.javaClass.simpleName))
            ProgressCenter.end(t.message ?: "install failed")
            throw if (t is IOException) t else IOException(t.message ?: "install failed", t)
        }
    }

    fun cancel() {
        cancelFlag.set(true)
    }

    fun delete(name: String): Boolean {
        val sys = validateName(name)
        val dir = proroot.systemDir(sys)
        if (!dir.exists()) return false
        JobManager.killAllFor(sys)
        val ok = dir.deleteRecursively()
        proroot.invalidateCache()
        return ok
    }

    fun rename(old: String, new: String): Boolean {
        val a = proroot.systemDir(validateName(old))
        val b = proroot.systemDir(validateName(new))
        if (!a.exists()) throw IOException("system '$old' does not exist")
        if (b.exists()) throw IOException("system '$new' already exists")
        return a.renameTo(b)
    }

    fun duplicate(name: String, newName: String): SystemInfo {
        val src = proroot.systemDir(validateName(name))
        val dstName = validateName(newName)
        val dst = proroot.systemDir(dstName)
        if (!src.exists()) throw IOException("system '$name' does not exist")
        if (dst.exists()) throw IOException("system '$dstName' already exists")
        val tmpTar = File(proroot.downloadsDir, "dup-$dstName.tar.gz")
        Archive.tarGz(src, tmpTar)
        val tmp = File(proroot.rootfsRoot, ".tmp-$dstName")
        tmp.deleteRecursively()
        tmp.mkdirs()
        Archive.untarGz(tmpTar, tmp)
        tmpTar.delete()
        applyDefaults(tmp)
        if (!tmp.renameTo(dst)) throw IOException("failed to create $dstName")
        return proroot.listSystems().first { it.name == dstName }
    }

    /** Resolve a preset name or URL to an ordered list of candidate tarball URLs. */
    fun resolveCandidates(source: String): List<String> {
        val s = source.trim()
        val bases: List<String> = if (s.startsWith("http://") || s.startsWith("https://")) {
            if (s.endsWith(".tar.gz") || s.endsWith(".tgz")) return listOf(s)
            listOf(s) + mirrorSwaps(s)
        } else {
            val primary = presets()[s] ?: throw IllegalArgumentException(
                "unknown source '$s'. Use a preset (${presets().keys.joinToString()}) or a direct https URL"
            )
            listOf(primary) + mirrorSwaps(primary)
        }

        val out = LinkedHashSet<String>()
        var lastError: Throwable? = null
        for (base in bases) {
            try {
                val direct = if (base.endsWith(".tar.gz") || base.endsWith(".tgz")) base else discoverInDirectory(base)
                out.add(direct)
                out.addAll(mirrorSwaps(direct))
            } catch (t: Throwable) {
                lastError = t
                AppLog.w("Rootfs", "cannot resolve $base: ${t.message}")
            }
        }
        if (out.isEmpty()) {
            throw IOException("cannot resolve rootfs source '$source': ${lastError?.message}", lastError)
        }
        return out.toList()
    }

    /** Rewrite a URL between the Tsinghua mirror and the upstream cdimage host. */
    private fun mirrorSwaps(url: String): List<String> {
        val out = ArrayList<String>(2)
        if (url.contains("mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/")) {
            out.add(url.replace("https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/", "https://cdimage.ubuntu.com/"))
        } else if (url.contains("cdimage.ubuntu.com/")) {
            out.add(url.replace("https://cdimage.ubuntu.com/", "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/"))
        }
        return out
    }

    private fun discoverInDirectory(base: String): String {
        val normalized = if (base.endsWith("/")) base else "$base/"
        val html = httpGet(normalized)
        val candidates = Regex("""href="([^"]*?(?:arm64|aarch64)[^"]*?\.tar\.gz)"""")
            .findAll(html)
            .map { it.groupValues[1] }
            .filter { !it.contains("minimal") && !it.contains("netboot") }
            .toList()
        val pick = candidates.sortedDescending().firstOrNull()
            ?: throw IOException("no arm64 rootfs found at $normalized")
        return URL(URL(normalized), pick).toString()
    }

    private fun httpGet(url: String): String {
        var lastError: Throwable? = null
        for (attempt in 1..3) {
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 25_000
                    readTimeout = 45_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "proroom/1.0 (Android)")
                }
                try {
                    if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode} for $url")
                    return conn.inputStream.bufferedReader().readText()
                } finally {
                    conn.disconnect()
                }
            } catch (t: Throwable) {
                lastError = t
                Thread.sleep(1200L * attempt)
            }
        }
        throw IOException("cannot reach $url: ${lastError?.message}", lastError)
    }

    fun download(url: String, dest: File, onProgress: (Long, Long) -> Unit) {
        dest.parentFile?.mkdirs()
        var existing = if (dest.isFile) dest.length() else 0L
        var lastError: Throwable? = null
        for (attempt in 1..3) {
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 30_000
                    readTimeout = 90_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "proroom/1.0 (Android)")
                    if (existing > 0) setRequestProperty("Range", "bytes=$existing-")
                }
                try {
                    val code = conn.responseCode
                    if (code == 416) {
                        // Already complete.
                        onProgress(dest.length(), dest.length())
                        return
                    }
                    if (code !in 200..299) throw IOException("HTTP $code for $url")
                    val append = code == 206 && existing > 0
                    if (!append) existing = 0
                    val total = conn.contentLengthLong.let { if (it > 0) it + existing else -1 }
                    BufferedInputStream(conn.inputStream).use { input ->
                        FileOutputStream(dest, append).use { output ->
                            val buf = ByteArray(128 * 1024)
                            var done = existing
                            var last = 0L
                            while (true) {
                                if (cancelFlag.get()) throw IOException("download cancelled")
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                done += n
                                val now = System.currentTimeMillis()
                                if (now - last > 400) {
                                    last = now
                                    onProgress(done, total)
                                }
                            }
                            onProgress(done, total)
                        }
                    }
                    return
                } finally {
                    conn.disconnect()
                }
            } catch (t: Throwable) {
                lastError = t
                existing = if (dest.isFile) dest.length() else 0L
                Thread.sleep(1500L * attempt)
            }
        }
        throw IOException("download failed: ${lastError?.message}", lastError)
    }

    private fun verifyGzip(file: File) {
        BufferedInputStream(file.inputStream()).use { input ->
            val magic = ByteArray(2)
            if (input.read(magic) != 2 || magic[0] != 0x1f.toByte() || magic[1] != 0x8b.toByte()) {
                file.delete()
                throw IOException("downloaded file is not a gzip archive (server may have returned an HTML error page)")
            }
        }
    }

    private fun applyDefaults(root: File) {
        for (d in listOf("dev", "proc", "sys", "tmp", "run", "root", "var/tmp")) {
            File(root, d).mkdirs()
        }
        try {
            android.system.Os.chmod(File(root, "tmp").absolutePath, 0x1FF)
            android.system.Os.chmod(File(root, "var/tmp").absolutePath, 0x1FF)
        } catch (_: Throwable) {
        }
        writeIfMissing(
            File(root, "etc/resolv.conf"),
            "nameserver 223.5.5.5\nnameserver 1.1.1.1\nnameserver 8.8.8.8\n"
        )
        writeIfMissing(
            File(root, "etc/hosts"),
            "127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n"
        )
    }

    private fun writeIfMissing(file: File, content: String) {
        try {
            file.parentFile?.mkdirs()
            if (!file.exists() || file.length() == 0L) file.writeText(content)
        } catch (_: Throwable) {
        }
    }

    companion object {
        fun human(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024) return String.format(java.util.Locale.US, "%.1f KB", kb)
            val mb = kb / 1024.0
            if (mb < 1024) return String.format(java.util.Locale.US, "%.1f MB", mb)
            return String.format(java.util.Locale.US, "%.2f GB", mb / 1024.0)
        }
    }
}
