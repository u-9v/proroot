package io.proroom.app.core

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class BackupInfo(
    val id: String,
    val name: String,
    val system: String,
    val createdAt: Long,
    val sizeBytes: Long,
    val note: String,
    val file: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("system", system)
        put("created_at", createdAt)
        put("created_at_text", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(createdAt)))
        put("size_bytes", sizeBytes)
        put("size_text", RootfsManager.human(sizeBytes))
        put("note", note)
        put("path", file)
    }
}

/** Tracks the single long running maintenance operation (backup/restore/import/export). */
object ProgressCenter {
    data class Task(
        val kind: String,
        val subject: String,
        val message: String,
        val percent: Int,
        val running: Boolean,
        val startedAt: Long,
        val error: String? = null
    )

    @Volatile
    var current: Task? = null
        private set

    fun begin(kind: String, subject: String, message: String) {
        current = Task(kind, subject, message, 0, true, System.currentTimeMillis())
    }

    fun update(message: String, percent: Int) {
        val c = current ?: return
        current = c.copy(message = message, percent = if (percent < 0) c.percent else percent.coerceIn(0, 100))
    }

    fun end(error: String? = null) {
        val c = current ?: return
        current = c.copy(running = false, percent = if (error == null) 100 else c.percent, error = error)
    }
}

/**
 * Backup / restore / export / import of guest root filesystems.
 *
 * Layout: filesDir/backups/<id>.tar.gz plus <id>.json metadata.
 * All archives are plain tar.gz so they can be moved between devices.
 */
class BackupManager(private val ctx: Context) {

    private val proroot = Proroot(ctx)
    private val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)

    fun list(): List<BackupInfo> {
        val files = proroot.backupsDir.listFiles { f -> f.isFile && f.name.endsWith(".tar.gz") } ?: return emptyList()
        return files.mapNotNull { f ->
            val id = f.name.removeSuffix(".tar.gz")
            val meta = readMeta(id)
            BackupInfo(
                id = id,
                name = meta?.optString("name")?.takeIf { it.isNotBlank() } ?: id,
                system = meta?.optString("system") ?: "",
                createdAt = meta?.optLong("created_at") ?: f.lastModified(),
                sizeBytes = f.length(),
                note = meta?.optString("note") ?: "",
                file = f.absolutePath
            )
        }.sortedByDescending { it.createdAt }
    }

    fun get(id: String): BackupInfo? = list().firstOrNull { it.id == id }

    private fun readMeta(id: String): JSONObject? = try {
        val f = File(proroot.backupsDir, "$id.json")
        if (f.isFile) JSONObject(f.readText()) else null
    } catch (_: Throwable) {
        null
    }

    fun create(system: String, name: String?, note: String?): BackupInfo {
        if (!proroot.exists(system)) throw IOException("system '$system' is not installed")
        JobManager.killAllFor(system)
        val id = "b" + stamp.format(Date()) + "-" + UUID.randomUUID().toString().take(4)
        val out = File(proroot.backupsDir, "$id.tar.gz")
        val displayName = name?.takeIf { it.isNotBlank() } ?: "$system ${stamp.format(Date())}"

        ProgressCenter.begin("backup", displayName, "packing $system")
        try {
            var last = 0L
            val bytes = Archive.tarGz(proroot.systemDir(system), out) { done ->
                val now = System.currentTimeMillis()
                if (now - last > 500) {
                    last = now
                    ProgressCenter.update("packing ${RootfsManager.human(done)}", -1)
                }
            }
            val meta = JSONObject().apply {
                put("id", id)
                put("name", displayName)
                put("system", system)
                put("created_at", System.currentTimeMillis())
                put("uncompressed_bytes", bytes)
                put("note", note ?: "")
                put("app_version", "1.0.0")
            }
            File(proroot.backupsDir, "$id.json").writeText(meta.toString(2))
            ProgressCenter.end()
            AppLog.i("Backup", "created $id for $system (${RootfsManager.human(out.length())})")
            return BackupInfo(id, displayName, system, meta.optLong("created_at"), out.length(), note ?: "", out.absolutePath)
        } catch (t: Throwable) {
            out.delete()
            ProgressCenter.end(t.message ?: "backup failed")
            throw if (t is IOException) t else IOException(t.message ?: "backup failed", t)
        }
    }

    fun delete(id: String): Boolean {
        val archive = File(proroot.backupsDir, "$id.tar.gz")
        val meta = File(proroot.backupsDir, "$id.json")
        val a = archive.delete()
        meta.delete()
        return a
    }

    fun rename(id: String, newName: String): Boolean {
        val metaFile = File(proroot.backupsDir, "$id.json")
        if (!metaFile.isFile) return false
        val meta = JSONObject(metaFile.readText())
        meta.put("name", newName)
        metaFile.writeText(meta.toString(2))
        return true
    }

    /**
     * Restore a backup into a system. The previous content is snapshotted first
     * unless [keepSnapshot] is false.
     */
    fun restore(id: String, targetSystem: String, keepSnapshot: Boolean = true): SystemInfo {
        val info = get(id) ?: throw IOException("backup '$id' not found")
        val archive = File(info.file)
        if (!archive.isFile) throw IOException("backup archive missing: ${info.file}")
        val target = proroot.systemDir(targetSystem)
        JobManager.killAllFor(targetSystem)

        ProgressCenter.begin("restore", targetSystem, "restoring ${info.name}")
        val incoming = File(proroot.rootfsRoot, ".tmp-restore-$targetSystem")
        try {
            incoming.deleteRecursively()
            incoming.mkdirs()
            ProgressCenter.update("unpacking ${RootfsManager.human(archive.length())}", 10)
            Archive.untarGz(archive, incoming)
            if (!File(incoming, "bin/sh").exists()) throw IOException("backup does not contain a usable rootfs")

            if (keepSnapshot && target.exists()) {
                ProgressCenter.update("snapshotting current system", 60)
                try {
                    create(targetSystem, "auto-before-restore ${stamp.format(Date())}", "automatic snapshot")
                } catch (t: Throwable) {
                    AppLog.w("Backup", "auto snapshot failed: ${t.message}")
                }
            }

            ProgressCenter.update("swapping filesystem", 80)
            val trash = File(proroot.rootfsRoot, ".trash-$targetSystem-${System.currentTimeMillis()}")
            if (target.exists()) {
                if (!target.renameTo(trash)) throw IOException("cannot move current system aside")
            }
            if (!incoming.renameTo(target)) {
                incoming.copyRecursively(target, overwrite = true)
                incoming.deleteRecursively()
            }
            trash.deleteRecursively()
            proroot.invalidateCache()
            ProgressCenter.end()
            AppLog.i("Backup", "restored ${info.id} into $targetSystem")
            return proroot.listSystems().firstOrNull { it.name == targetSystem }
                ?: throw IOException("restore finished but system is missing")
        } catch (t: Throwable) {
            incoming.deleteRecursively()
            ProgressCenter.end(t.message ?: "restore failed")
            throw if (t is IOException) t else IOException(t.message ?: "restore failed", t)
        }
    }

    /**
     * Export a live system to an arbitrary writable path (for example
     * /sdcard/Download/ubuntu.tar.gz). Returns the resulting file.
     */
    fun export(system: String, destPath: String?): File {
        if (!proroot.exists(system)) throw IOException("system '$system' is not installed")
        JobManager.killAllFor(system)
        val dest = resolveDest(destPath, "$system-${stamp.format(Date())}.tar.gz")
        ProgressCenter.begin("export", system, "exporting to ${dest.absolutePath}")
        try {
            var last = 0L
            Archive.tarGz(proroot.systemDir(system), dest) { done ->
                val now = System.currentTimeMillis()
                if (now - last > 500) {
                    last = now
                    ProgressCenter.update("writing ${RootfsManager.human(done)}", -1)
                }
            }
            ProgressCenter.end()
            AppLog.i("Backup", "exported $system to ${dest.absolutePath}")
            return dest
        } catch (t: Throwable) {
            dest.delete()
            ProgressCenter.end(t.message ?: "export failed")
            throw if (t is IOException) t else IOException(t.message ?: "export failed", t)
        }
    }

    /** Export a stored backup file to a user visible location. */
    fun exportBackup(id: String, destPath: String?): File {
        val info = get(id) ?: throw IOException("backup '$id' not found")
        val src = File(info.file)
        val dest = resolveDest(destPath, "${info.name.replace(Regex("[^A-Za-z0-9._-]"), "_")}.tar.gz")
        ProgressCenter.begin("export", id, "copying to ${dest.absolutePath}")
        try {
            src.copyTo(dest, overwrite = true)
            ProgressCenter.end()
            return dest
        } catch (t: Throwable) {
            ProgressCenter.end(t.message ?: "export failed")
            throw IOException(t.message ?: "export failed", t)
        }
    }

    /** Import an archive from disk as a new (or replacement) system. */
    fun importArchive(archivePath: String, name: String, overwrite: Boolean = false): SystemInfo {
        val src = File(archivePath)
        if (!src.isFile) throw IOException("archive not found: $archivePath")
        if (src.length() < 1024) throw IOException("archive too small: $archivePath")
        val sys = name.trim()
        if (!sys.matches(Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,31}$"))) {
            throw IOException("invalid system name '$sys'")
        }
        val target = proroot.systemDir(sys)
        if (target.exists() && !overwrite) {
            throw IOException("system '$sys' already exists (set overwrite=true to replace it)")
        }

        ProgressCenter.begin("import", sys, "importing ${src.name}")
        val incoming = File(proroot.rootfsRoot, ".tmp-import-$sys")
        try {
            incoming.deleteRecursively()
            incoming.mkdirs()
            Archive.untarGz(src, incoming)
            if (!File(incoming, "bin/sh").exists()) throw IOException("archive does not contain a Linux rootfs")
            if (target.exists()) target.deleteRecursively()
            if (!incoming.renameTo(target)) {
                incoming.copyRecursively(target, overwrite = true)
                incoming.deleteRecursively()
            }
            ProgressCenter.end()
            return proroot.listSystems().first { it.name == sys }
        } catch (t: Throwable) {
            incoming.deleteRecursively()
            ProgressCenter.end(t.message ?: "import failed")
            throw if (t is IOException) t else IOException(t.message ?: "import failed", t)
        }
    }

    /** Default writable destinations for exports. */
    fun defaultExportDir(): File {
        val external = ctx.getExternalFilesDir(null)
        val dir = if (external != null) File(external, "exports") else File(ctx.filesDir, "exports")
        dir.mkdirs()
        return dir
    }

    private fun resolveDest(destPath: String?, fallbackName: String): File {
        if (destPath.isNullOrBlank()) return File(defaultExportDir(), fallbackName)
        var f = File(destPath)
        if (f.isDirectory || destPath.endsWith("/")) {
            f.mkdirs()
            f = File(f, fallbackName)
        }
        val parent = f.parentFile
        if (parent != null && !parent.exists()) {
            if (!parent.mkdirs()) throw IOException("cannot create directory ${parent.absolutePath}")
        }
        val canWrite = parent?.canWrite() ?: false
        if (!canWrite) {
            throw IOException("destination is not writable: ${parent?.absolutePath ?: destPath}. " +
                    "Grant 'All files access' to proroom or export to ${defaultExportDir().absolutePath}")
        }
        return f
    }
}
