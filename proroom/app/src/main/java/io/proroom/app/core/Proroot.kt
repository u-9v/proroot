package io.proroom.app.core

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

data class SystemInfo(
    val name: String,
    val path: String,
    val installed: Boolean,
    val sizeBytes: Long,
    val fileCount: Int,
    val createdAt: Long,
    val hasShell: Boolean,
    val prettyName: String?
)

/**
 * Thin wrapper around the proroot launcher shipped in jniLibs.
 *
 * proroot expects to be executed directly (it is a PIE binary, not a JNI
 * library). Android only allows exec from the app's native library directory,
 * which is exactly where the packaging step puts the five .so files.
 */
class Proroot(private val ctx: Context) {

    companion object {
        const val DEFAULT_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/games"

        val REQUIRED_LIBS = listOf(
            "libproroot.so",
            "libproroot-runtime.so",
            "libproroot-linker.so",
            "libproroot-bridge.so",
            "libproroot-stub-loader.so"
        )

        /**
         * Default rootfs sources (arm64). The Tsinghua mirror is used first because
         * it is reliably reachable from mainland China; RootfsManager automatically
         * falls back to cdimage.ubuntu.com when a mirror is unavailable.
         */
        val PRESETS = linkedMapOf(
            "ubuntu" to "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/",
            "ubuntu22" to "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/releases/22.04/release/"
        )
    }

    val nativeDir: File = File(ctx.applicationInfo.nativeLibraryDir)
    val launcher: File = File(nativeDir, "libproroot.so")
    val rootfsRoot: File = File(ctx.filesDir, "rootfs")
    val backupsDir: File = File(ctx.filesDir, "backups")
    val downloadsDir: File = File(ctx.cacheDir, "downloads")

    @Volatile
    private var cacheAt: Long = 0L

    @Volatile
    private var cacheList: List<SystemInfo>? = null

    init {
        rootfsRoot.mkdirs()
        backupsDir.mkdirs()
        downloadsDir.mkdirs()
    }

    fun missingLibs(): List<String> = REQUIRED_LIBS.filter { !File(nativeDir, it).isFile }

    fun isRuntimeReady(): Boolean = missingLibs().isEmpty() && launcher.canExecute()

    fun systemDir(name: String): File = File(rootfsRoot, name)

    fun exists(name: String): Boolean = File(systemDir(name), "bin/sh").exists() ||
            File(systemDir(name), "usr/bin/env").exists()

    fun listSystems(force: Boolean = false): List<SystemInfo> {
        val now = System.currentTimeMillis()
        val cached = cacheList
        if (!force && cached != null && now - cacheAt < 20_000) return cached
        val computed = scanSystems()
        cacheList = computed
        cacheAt = now
        return computed
    }

    fun invalidateCache() {
        cacheAt = 0L
        cacheList = null
    }

    private fun scanSystems(): List<SystemInfo> {
        val dirs = rootfsRoot.listFiles { f -> f.isDirectory && !f.name.startsWith(".tmp-") } ?: return emptyList()
        return dirs.sortedBy { it.name }.map { dir ->
            val size = dirSize(dir.toPath())
            SystemInfo(
                name = dir.name,
                path = dir.absolutePath,
                installed = true,
                sizeBytes = size.first,
                fileCount = size.second,
                createdAt = dir.lastModified(),
                hasShell = File(dir, "bin/sh").exists(),
                prettyName = readPrettyName(dir)
            )
        }
    }

    fun readPrettyName(dir: File): String? {
        return try {
            val f = File(dir, "etc/os-release")
            if (!f.isFile) return null
            f.readLines().firstOrNull { it.startsWith("PRETTY_NAME=") }
                ?.substringAfter("=")?.trim()?.trim('"')
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * proroot's launcher requires "host:guest" for -b. The public README also
     * documents a bare host path, but the build bundled with proroom rejects
     * it with "bad bind format (expected host:guest)", which prevents the guest
     * from starting at all. Normalize every entry so both forms work and a
     * stale preference can never brick the runtime again.
     */
    fun normalizeBind(spec: String): String {
        val s = spec.trim()
        if (s.isEmpty()) return s
        // A trailing '!' tells proroot not to dereference a symlinked guest path.
        val bang = if (s.endsWith("!")) "!" else ""
        val body = if (bang.isEmpty()) s else s.dropLast(1)
        if (body.contains(':')) return body + bang
        return "$body:$body$bang"
    }

    fun resolveBinds(): List<String> =
        Config.binds(ctx).map { normalizeBind(it) }.filter { it.isNotEmpty() }

    /** Build the argv used to enter the guest. */
    fun buildCommand(
        system: String,
        command: String,
        workdir: String = "/root",
        binds: List<String>? = null
    ): List<String> {
        val root = systemDir(system)
        val argv = ArrayList<String>(24)
        argv.add(launcher.absolutePath)
        argv.add("-r")
        argv.add(root.absolutePath)
        argv.add("-0")
        argv.add("--link2symlink")
        argv.add("-w")
        argv.add(workdir)
        for (raw in (binds ?: resolveBinds())) {
            val b = normalizeBind(raw)
            if (b.isEmpty()) continue
            argv.add("-b")
            argv.add(b)
        }
        argv.add("/bin/sh")
        argv.add("-c")
        argv.add(command)
        return argv
    }

    fun buildEnvironment(extra: Map<String, String> = emptyMap()): Map<String, String> {
        val env = HashMap<String, String>()
        env.putAll(System.getenv())
        env["PROROOT_TMP_DIR"] = ctx.filesDir.absolutePath
        env["HOME"] = "/root"
        env["PATH"] = DEFAULT_PATH
        env["TERM"] = "xterm-256color"
        env["LANG"] = "C.UTF-8"
        env["LC_ALL"] = "C.UTF-8"
        env["TMPDIR"] = "/tmp"
        env["SHELL"] = "/bin/sh"
        // Never leak the host loader configuration into the guest.
        env.remove("LD_PRELOAD")
        env.remove("LD_LIBRARY_PATH")
        env.remove("LD_ASSUME_KERNEL")
        if (Config.prorootVerbose(ctx)) {
            env["PROROOT_VERBOSE"] = "1"
            env["PROROOT_LOG_APPEND"] = File(ctx.filesDir, "proroot-verbose.log").absolutePath
        }
        env.putAll(extra)
        return env
    }

    @Throws(IOException::class)
    fun start(
        system: String,
        command: String,
        workdir: String = "/root",
        extraEnv: Map<String, String> = emptyMap()
    ): Process {
        val dir = systemDir(system)
        if (!dir.isDirectory) {
            throw IOException("system '$system' is not installed (missing ${dir.absolutePath})")
        }
        if (!isRuntimeReady()) {
            throw IOException("proroot runtime incomplete, missing: ${missingLibs().joinToString()}")
        }
        val pb = ProcessBuilder(buildCommand(system, command, workdir))
        pb.directory(ctx.filesDir)
        pb.redirectErrorStream(true)
        pb.environment().clear()
        pb.environment().putAll(buildEnvironment(extraEnv))
        return pb.start()
    }

    /** Run a command and capture all output. Used by short, internal operations. */
    fun runOnce(
        system: String,
        command: String,
        timeoutMs: Long = 60_000,
        workdir: String = "/root"
    ): ExecResult {
        val started = System.currentTimeMillis()
        return try {
            val p = start(system, command, workdir)
            val out = StringBuilder()
            val reader = Thread {
                try {
                    p.inputStream.bufferedReader().forEachLine { line ->
                        synchronized(out) {
                            if (out.length < 262_144) out.append(line).append('\n')
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            reader.start()
            val done = p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!done) {
                ProcUtil.killTree(p)
                reader.join(1500)
                ExecResult(-1, out.toString(), System.currentTimeMillis() - started, true)
            } else {
                reader.join(3000)
                ExecResult(p.exitValue(), out.toString(), System.currentTimeMillis() - started, false)
            }
        } catch (t: Throwable) {
            AppLog.e("Proroot", "runOnce failed: $command", t)
            ExecResult(-1, "error: ${t.message}", System.currentTimeMillis() - started, false)
        }
    }

    data class ExecResult(
        val exitCode: Int,
        val output: String,
        val durationMs: Long,
        val timedOut: Boolean
    )

    private fun dirSize(root: Path): Pair<Long, Int> {
        var bytes = 0L
        var count = 0
        try {
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isRegularFile) {
                        bytes += attrs.size()
                        count++
                    } else if (attrs.isSymbolicLink) {
                        count++
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                    FileVisitResult.CONTINUE
            })
        } catch (_: Throwable) {
        }
        return bytes to count
    }

    data class LibInfo(val name: String, val size: Long, val sha256: String)

    /**
     * SHA-256 of the five native components. The bundled proroot build is not
     * always identical to a public release, so report it explicitly instead of
     * guessing compatibility from the README.
     */
    fun libInfo(): List<LibInfo> = REQUIRED_LIBS.map { name ->
        val f = File(nativeDir, name)
        if (!f.isFile) {
            LibInfo(name, 0L, "missing")
        } else {
            val digest = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            val hex = digest.digest().joinToString("") { b -> "%02x".format(b.toInt() and 0xff) }
            LibInfo(name, f.length(), hex)
        }
    }

    fun diskFree(): Long = try {
        ctx.filesDir.usableSpace
    } catch (_: Throwable) {
        0L
    }
}
