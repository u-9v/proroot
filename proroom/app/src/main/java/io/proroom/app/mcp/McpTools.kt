package io.proroom.app.mcp

import android.content.Context
import android.os.Build
import io.proroom.app.core.AppLog
import io.proroom.app.core.Archive
import io.proroom.app.core.BackupManager
import io.proroom.app.core.Config
import io.proroom.app.core.Diagnostics
import io.proroom.app.core.FsApi
import io.proroom.app.core.InstallProgress
import io.proroom.app.core.JobManager
import io.proroom.app.core.ProgressCenter
import io.proroom.app.core.Proroot
import io.proroom.app.core.RootfsManager
import io.proroom.app.core.SysInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * The MCP tool surface. Every capability of the app is reachable here: command
 * execution, full filesystem control of the guest, system lifecycle, and
 * backup/export/import/restore.
 */
class McpTools(private val ctx: Context) {

    private val proroot = Proroot(ctx)
    private val rootfs = RootfsManager(ctx)
    private val backups = BackupManager(ctx)
    private val fs = FsApi(ctx)
    private val background = Executors.newCachedThreadPool()

    private class Tool(
        val name: String,
        val description: String,
        val schema: JSONObject,
        val handler: (JSONObject) -> JSONObject
    )

    private val tools = LinkedHashMap<String, Tool>()

    init {
        registerSystemTools()
        registerExecTools()
        registerFsTools()
        registerBackupTools()
        registerMetaTools()
    }

    // ---------------------------------------------------------------- helpers

    private fun tool(
        name: String,
        description: String,
        props: LinkedHashMap<String, JSONObject> = LinkedHashMap(),
        required: List<String> = emptyList(),
        handler: (JSONObject) -> JSONObject
    ) {
        tools[name] = Tool(name, description, J.schema(props, required), handler)
    }

    private fun str(desc: String, default: String? = null) = J.prop("string", desc, default = default)
    private fun int(desc: String, default: Int? = null) = J.prop("integer", desc, default = default)
    private fun bool(desc: String, default: Boolean? = null) = J.prop("boolean", desc, default = default)

    fun listJson(): JSONArray = JSONArray().apply {
        tools.values.forEach { t ->
            put(JSONObject().apply {
                put("name", t.name)
                put("description", t.description)
                put("inputSchema", t.schema)
            })
        }
    }

    fun dispatch(name: String, args: JSONObject): JSONObject {
        if (name == "__list__") return JSONObject().put("tools", listJson())
        val t = tools[name] ?: throw RpcError(-32602, "unknown tool '$name'. Call tools/list to see available tools")
        val result = try {
            t.handler(args)
        } catch (e: RpcError) {
            throw e
        } catch (t2: Throwable) {
            AppLog.e("Tools", "tool $name failed", t2)
            JSONObject().apply {
                put("ok", false)
                put("error", t2.message ?: t2.javaClass.simpleName)
                put("tool", name)
            }
        }
        return JSONObject().apply {
            put("content", JSONArray().put(JSONObject().apply {
                put("type", "text")
                put("text", result.toString())
            }))
            put("isError", !result.optBoolean("ok", true))
        }
    }

    private fun systemArg(a: JSONObject): String {
        val requested = a.jstr("system")
        val resolved = Config.resolveSystem(ctx, requested)
        if (!proroot.systemDir(resolved).isDirectory) {
            throw RpcError(-32602, "system '$resolved' is not installed. Use proroom_install_system first or proroom_list_systems")
        }
        return resolved
    }

    private fun mcpUrl(): String {
        val ip = SysInfo.localIps().firstOrNull() ?: "127.0.0.1"
        return "http://$ip:${Config.mcpPort(ctx)}/mcp"
    }

    private fun appVersion(): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "1.0.0"
    } catch (_: Throwable) {
        "1.0.0"
    }

    private fun systemJson(name: String): JSONObject {
        val info = proroot.listSystems().firstOrNull { it.name == name }
        return JSONObject().apply {
            put("name", name)
            put("path", proroot.systemDir(name).absolutePath)
            put("pretty_name", info?.prettyName ?: JSONObject.NULL)
            put("size_bytes", info?.sizeBytes ?: 0L)
            put("size_text", RootfsManager.human(info?.sizeBytes ?: 0L))
            put("files", info?.fileCount ?: 0)
        }
    }

    // ------------------------------------------------------------ system tools

    private fun registerSystemTools() {
        tool(
            "proroom_status",
            "Overview of this proroom device: runtime readiness, installed Linux systems, MCP endpoint, storage. " +
                "Call this first in a new session.",
            LinkedHashMap()
        ) {
            val systems = proroot.listSystems()
            val def = Config.resolveSystem(ctx, null)
            J.obj(
                "ok" to true,
                "app" to J.obj("name" to "proroom", "version" to appVersion(), "package" to ctx.packageName),
                "device" to SysInfo.deviceJson(ctx),
                "runtime_ready" to proroot.isRuntimeReady(),
                "missing_native_libs" to J.arr(proroot.missingLibs()),
                "binds" to J.arr(proroot.resolveBinds()),
                "default_system" to def,
                "installed_systems" to J.arr(systems.map {
                    J.obj(
                        "name" to it.name,
                        "pretty_name" to it.prettyName,
                        "size_text" to RootfsManager.human(it.sizeBytes),
                        "has_shell" to it.hasShell
                    )
                }),
                "mcp" to J.obj(
                    "url" to mcpUrl(),
                    "port" to Config.mcpPort(ctx),
                    "token_required" to Config.mcpToken(ctx).isNotEmpty(),
                    "lan_access" to Config.mcpBindLan(ctx)
                ),
                "disk_free" to RootfsManager.human(proroot.diskFree()),
                "running_jobs" to JobManager.runningCount()
            )
        }

        tool(
            "proroom_diagnostics",
            "Run self checks (native libs, exec permission, guest shell, DNS, storage) and get concrete fix suggestions. " +
                "Use this whenever a command fails unexpectedly.",
            linkedMapOf("system" to str("Target system; defaults to the configured default"))
        ) { a ->
            Diagnostics(ctx).run(a.jstr("system"))
        }

        tool(
            "proroom_list_systems",
            "List installed Linux systems with size and distro name.",
            LinkedHashMap()
        ) {
            val list = proroot.listSystems()
            J.obj(
                "ok" to true,
                "count" to list.size,
                "default_system" to Config.resolveSystem(ctx, null),
                "systems" to J.arr(list.map {
                    J.obj(
                        "name" to it.name,
                        "pretty_name" to it.prettyName,
                        "path" to it.path,
                        "size_bytes" to it.sizeBytes,
                        "size_text" to RootfsManager.human(it.sizeBytes),
                        "files" to it.fileCount,
                        "has_shell" to it.hasShell
                    )
                })
            )
        }

        tool(
            "proroom_install_system",
            "Install a new Linux system from an Ubuntu base arm64 rootfs. " +
                "'source' may be a preset (ubuntu, ubuntu22) or a direct https URL to a .tar.gz rootfs. " +
                "Downloading takes several minutes; pass wait=false to run in background and poll proroom_progress.",
            linkedMapOf(
                "name" to str("New system name, e.g. ubuntu, debian12, work. Allowed: letters digits . _ -"),
                "source" to str("Preset name (ubuntu, ubuntu22) or direct https URL to an arm64 rootfs tar.gz", "ubuntu"),
                "wait" to bool("Wait for completion (default true). When false the install runs in background", true)
            ),
            listOf("name")
        ) { a ->
            val name = rootfs.validateName(a.jstr("name") ?: throw RpcError(-32602, "name required"))
            if (proroot.exists(name)) throw RpcError(-32602, "system '$name' already exists")
            val source = a.jstr("source", "ubuntu")
            val wait = a.jbool("wait", true)

            if (!wait) {
                ProgressCenter.begin("install", name, "starting install of $name")
                background.execute {
                    try {
                        rootfs.install(name, source) { p -> ProgressCenter.update("${p.phase}: ${p.message}", p.percent) }
                        ProgressCenter.end()
                    } catch (t: Throwable) {
                        ProgressCenter.end(t.message ?: "install failed")
                        AppLog.e("Tools", "background install failed", t)
                    }
                }
                return@tool J.obj(
                    "ok" to true,
                    "accepted" to true,
                    "system" to name,
                    "message" to "install started in background; poll proroom_progress",
                    "source" to source
                )
            }

            val started = System.currentTimeMillis()
            val info = rootfs.install(name, source) { p: InstallProgress ->
                ProgressCenter.update("${p.phase}: ${p.message}", p.percent)
            }
            J.obj(
                "ok" to true,
                "system" to info.name,
                "pretty_name" to info.prettyName,
                "size_text" to RootfsManager.human(info.sizeBytes),
                "files" to info.fileCount,
                "elapsed_ms" to (System.currentTimeMillis() - started),
                "next" to "run proroom_exec with command 'apt-get update && apt-get install -y curl' to verify networking"
            )
        }

        tool(
            "proroom_delete_system",
            "Delete an installed system and all of its files. Backups are kept.",
            linkedMapOf("system" to str("System to delete")),
            listOf("system")
        ) { a ->
            val name = rootfs.validateName(a.jstr("system") ?: throw RpcError(-32602, "system required"))
            val ok = rootfs.delete(name)
            if (ok && Config.defaultSystem(ctx) == name) {
                Config.setDefaultSystem(ctx, proroot.listSystems().firstOrNull()?.name ?: Config.DEFAULT_SYSTEM)
            }
            J.obj("ok" to ok, "deleted" to name)
        }

        tool(
            "proroom_progress",
            "Current long running maintenance task (install/backup/restore/import/export) with percentage.",
            LinkedHashMap()
        ) {
            val t = ProgressCenter.current
            J.obj(
                "ok" to true,
                "task" to if (t == null) JSONObject.NULL else J.obj(
                    "kind" to t.kind,
                    "subject" to t.subject,
                    "message" to t.message,
                    "percent" to t.percent,
                    "running" to t.running,
                    "started_at" to t.startedAt,
                    "error" to t.error
                )
            )
        }
    }

    // -------------------------------------------------------------- exec tools

    private fun registerExecTools() {
        tool(
            "proroom_exec",
            "Run a shell command inside the guest Linux system as fake root and return its combined stdout/stderr. " +
                "This is the primary way to install packages, edit configs with shell tools, start services, and fix problems. " +
                "Long output is truncated at 2MB. Default timeout 120s, max 900s.",
            linkedMapOf(
                "command" to str("Shell command executed with /bin/sh -c inside the guest"),
                "system" to str("Target system; defaults to the configured default"),
                "workdir" to str("Guest working directory", "/root"),
                "timeout_sec" to int("Timeout in seconds (1-900)", 120),
                "env" to J.prop("object", "Extra environment variables as a JSON object")
            ),
            listOf("command")
        ) { a ->
            val sys = systemArg(a)
            val cmd = a.jstr("command") ?: throw RpcError(-32602, "command required")
            val workdir = a.jstr("workdir", "/root")
            val timeout = a.jint("timeout_sec", 120).coerceIn(1, 900) * 1000L
            val env = J.stringMap(a, "env")
            val started = System.currentTimeMillis()
            val job = JobManager.start(ctx, sys, cmd, workdir, env, timeout)
            // Wait for completion without holding a lock; poll the job status.
            while (job.status == "running" && System.currentTimeMillis() - started < timeout + 5000) {
                Thread.sleep(80)
            }
            if (job.status == "running") {
                return@tool J.obj(
                    "ok" to true,
                    "job_id" to job.id,
                    "status" to "running",
                    "message" to "command still running; use proroom_job_output with this job_id",
                    "output" to job.output()
                )
            }
            J.obj(
                "ok" to (job.exitCode == 0),
                "job_id" to job.id,
                "system" to sys,
                "exit_code" to (job.exitCode ?: -1),
                "status" to job.status,
                "duration_ms" to job.elapsedMs(),
                "output" to cleanOutput(job.output()),
                "truncated" to job.truncated
            )
        }

        tool(
            "proroom_exec_start",
            "Start a long running command in the background and return a job id immediately. " +
                "Use proroom_job_output to stream its output.",
            linkedMapOf(
                "command" to str("Shell command executed with /bin/sh -c inside the guest"),
                "system" to str("Target system; defaults to the configured default"),
                "workdir" to str("Guest working directory", "/root"),
                "timeout_sec" to int("Hard timeout in seconds (1-7200)", 1800),
                "env" to J.prop("object", "Extra environment variables")
            ),
            listOf("command")
        ) { a ->
            val sys = systemArg(a)
            val job = JobManager.start(
                ctx, sys,
                a.jstr("command") ?: throw RpcError(-32602, "command required"),
                a.jstr("workdir", "/root"),
                J.stringMap(a, "env"),
                a.jint("timeout_sec", 1800).coerceIn(1, 7200) * 1000L
            )
            Thread.sleep(120)
            J.obj(
                "ok" to true,
                "job_id" to job.id,
                "system" to sys,
                "status" to job.status,
                "hint" to "poll proroom_job_output with this job_id"
            )
        }

        tool(
            "proroom_job_output",
            "Read output of a background job. Use offset to fetch only new bytes since the previous read.",
            linkedMapOf(
                "job_id" to str("Job id returned by proroom_exec_start"),
                "offset" to int("Byte offset to read from (0 = beginning)", 0)
            ),
            listOf("job_id")
        ) { a ->
            val id = a.jstr("job_id") ?: throw RpcError(-32602, "job_id required")
            val job = JobManager.get(id) ?: throw RpcError(-32602, "job '$id' not found")
            val offset = a.jint("offset", job.outputLength())
            J.obj(
                "ok" to true,
                "job_id" to job.id,
                "status" to job.status,
                "exit_code" to (job.exitCode ?: JSONObject.NULL),
                "offset" to offset,
                "output" to cleanOutput(job.output(offset)),
                "output_length" to job.outputLength(),
                "next_offset" to job.outputLength(),
                "truncated" to job.truncated
            )
        }

        tool(
            "proroom_job_kill",
            "Terminate a running job and its whole process tree.",
            linkedMapOf("job_id" to str("Job id")),
            listOf("job_id")
        ) { a ->
            val id = a.jstr("job_id") ?: throw RpcError(-32602, "job_id required")
            J.obj("ok" to JobManager.kill(id), "job_id" to id)
        }

        tool(
            "proroom_jobs",
            "List recent jobs (running and finished).",
            LinkedHashMap()
        ) {
            J.obj(
                "ok" to true,
                "running" to JobManager.runningCount(),
                "jobs" to JobManager.toJsonArray()
            )
        }
    }

    // ---------------------------------------------------------------- fs tools

    private fun registerFsTools() {
        tool(
            "proroom_fs_list",
            "List a directory inside the guest rootfs. Returns name, type, size, mode, mtime.",
            linkedMapOf(
                "path" to str("Absolute path inside the guest, e.g. /etc", "/"),
                "system" to str("Target system"),
                "show_hidden" to bool("Include dotfiles", true)
            )
        ) { a ->
            val sys = systemArg(a)
            val r = fs.list(sys, a.jstr("path", "/"), a.jbool("show_hidden", true))
            r.put("ok", true).put("system", sys)
        }

        tool(
            "proroom_fs_read",
            "Read a file inside the guest. Use encoding=base64 for binary files.",
            linkedMapOf(
                "path" to str("Absolute path inside the guest"),
                "system" to str("Target system"),
                "encoding" to J.prop("string", "text or base64", enum = listOf("text", "base64"), default = "text"),
                "max_bytes" to int("Maximum bytes to read (default 4MB)", 4 * 1024 * 1024)
            ),
            listOf("path")
        ) { a ->
            val sys = systemArg(a)
            val path = a.jstr("path") ?: throw RpcError(-32602, "path required")
            val max = a.jint("max_bytes", 4 * 1024 * 1024).toLong().coerceIn(1, 32L * 1024 * 1024)
            val encoding = a.jstr("encoding", "text")
            val stat = fs.stat(sys, path)
            if (encoding == "base64") {
                val bytes = fs.readBytes(sys, path, max)
                J.obj(
                    "ok" to true,
                    "system" to sys,
                    "path" to path,
                    "encoding" to "base64",
                    "size" to bytes.size,
                    "content" to android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP),
                    "stat" to stat
                )
            } else {
                val text = fs.readText(sys, path, max)
                J.obj(
                    "ok" to true,
                    "system" to sys,
                    "path" to path,
                    "encoding" to "text",
                    "size" to text.length,
                    "content" to text,
                    "stat" to stat
                )
            }
        }

        tool(
            "proroom_fs_write",
            "Create or overwrite a file inside the guest. Parent directories are created automatically. " +
                "Use encoding=base64 for binary payloads. mode is an octal string like '0755'.",
            linkedMapOf(
                "path" to str("Absolute path inside the guest"),
                "content" to str("File content (text, or base64 when encoding=base64)"),
                "system" to str("Target system"),
                "encoding" to J.prop("string", "text or base64", enum = listOf("text", "base64"), default = "text"),
                "mode" to str("Octal mode to apply after writing, e.g. 0644"),
                "append" to bool("Append instead of overwrite", false)
            ),
            listOf("path", "content")
        ) { a ->
            val sys = systemArg(a)
            val path = a.jstr("path") ?: throw RpcError(-32602, "path required")
            val content = a.jstr("content", "")
            val encoding = a.jstr("encoding", "text")
            val mode = a.jstr("mode")?.let { parseMode(it) }
            val bytes = if (encoding == "base64") {
                android.util.Base64.decode(content, android.util.Base64.DEFAULT)
            } else {
                content.toByteArray(Charsets.UTF_8)
            }
            val target = fs.resolve(sys, path)
            val written = if (a.jbool("append", false)) {
                target.parentFile?.mkdirs()
                java.io.FileOutputStream(target, true).use { it.write(bytes) }
                bytes.size.toLong()
            } else {
                fs.writeBytes(sys, path, bytes, mode)
            }
            mode?.let { fs.chmod(sys, path, it) }
            J.obj(
                "ok" to true,
                "system" to sys,
                "path" to path,
                "bytes_written" to written,
                "mode" to (a.jstr("mode") ?: JSONObject.NULL)
            )
        }

        tool(
            "proroom_fs_delete",
            "Delete a file, symlink or directory inside the guest. Directories require recursive=true when not empty.",
            linkedMapOf(
                "path" to str("Absolute path inside the guest"),
                "system" to str("Target system"),
                "recursive" to bool("Delete directories recursively", false)
            ),
            listOf("path")
        ) { a ->
            val sys = systemArg(a)
            val path = a.jstr("path") ?: throw RpcError(-32602, "path required")
            J.obj("ok" to fs.delete(sys, path, a.jbool("recursive", true)), "system" to sys, "path" to path)
        }

        tool(
            "proroom_fs_move",
            "Move/rename or copy a path inside the guest.",
            linkedMapOf(
                "from" to str("Source path inside the guest"),
                "to" to str("Destination path inside the guest"),
                "system" to str("Target system"),
                "copy" to bool("Copy instead of move", false),
                "overwrite" to bool("Overwrite destination when copying", false)
            ),
            listOf("from", "to")
        ) { a ->
            val sys = systemArg(a)
            val from = a.jstr("from") ?: throw RpcError(-32602, "from required")
            val to = a.jstr("to") ?: throw RpcError(-32602, "to required")
            val ok = if (a.jbool("copy", false)) {
                fs.copy(sys, from, to, a.jbool("overwrite", false))
            } else {
                fs.move(sys, from, to)
            }
            J.obj("ok" to ok, "system" to sys, "from" to from, "to" to to)
        }

        tool(
            "proroom_fs_stat",
            "Stat a path inside the guest (type, size, mode, mtime, symlink target).",
            linkedMapOf(
                "path" to str("Absolute path inside the guest"),
                "system" to str("Target system")
            ),
            listOf("path")
        ) { a ->
            val sys = systemArg(a)
            J.obj("ok" to true, "system" to sys, "stat" to fs.stat(sys, a.jstr("path") ?: "/"))
        }

        tool(
            "proroom_fs_mkdir",
            "Create a directory inside the guest (parents included).",
            linkedMapOf(
                "path" to str("Absolute path inside the guest"),
                "system" to str("Target system"),
                "mode" to str("Octal mode, e.g. 0755")
            ),
            listOf("path")
        ) { a ->
            val sys = systemArg(a)
            val path = a.jstr("path") ?: throw RpcError(-32602, "path required")
            J.obj("ok" to fs.mkdir(sys, path, a.jstr("mode")?.let { parseMode(it) }), "system" to sys, "path" to path)
        }

        tool(
            "proroom_fs_chmod",
            "Change POSIX permissions of a guest path. mode is octal, e.g. 0755 or 0600.",
            linkedMapOf(
                "path" to str("Absolute path inside the guest"),
                "mode" to str("Octal mode, e.g. 0755"),
                "system" to str("Target system")
            ),
            listOf("path", "mode")
        ) { a ->
            val sys = systemArg(a)
            val path = a.jstr("path") ?: throw RpcError(-32602, "path required")
            val mode = parseMode(a.jstr("mode") ?: throw RpcError(-32602, "mode required"))
            J.obj("ok" to fs.chmod(sys, path, mode), "system" to sys, "path" to path, "mode" to String.format("%04o", mode))
        }
    }

    /**
     * MCP clients are text consumers: strip ANSI escapes and cap the payload so a
     * verbose build log cannot blow up the JSON-RPC frame.
     */
    private fun cleanOutput(raw: String, limit: Int = 200_000): String {
        val noAnsi = raw.replace(Regex("\u001B\\[[0-9;?]*[A-Za-z]"), "")
        if (noAnsi.length <= limit) return noAnsi
        val omitted = noAnsi.length - limit
        return "[... $omitted chars omitted, showing the tail ...]\n" + noAnsi.takeLast(limit)
    }

    private fun parseMode(s: String): Int {
        val cleaned = s.trim().removePrefix("0o").removePrefix("0O")
        val v = cleaned.toIntOrNull(8) ?: throw RpcError(-32602, "invalid octal mode '$s'")
        return v and 0xFFF
    }

    // ------------------------------------------------------------ backup tools

    private fun registerBackupTools() {
        tool(
            "proroom_backup_create",
            "Create a full compressed snapshot of a system. Stored on the device, restorable later. " +
                "Runs synchronously; a 100MB rootfs takes roughly 10-30 seconds.",
            linkedMapOf(
                "system" to str("System to back up"),
                "name" to str("Human readable backup name"),
                "note" to str("Optional note stored with the backup")
            )
        ) { a ->
            val sys = systemArg(a)
            val info = backups.create(sys, a.jstr("name"), a.jstr("note"))
            J.obj("ok" to true, "backup" to info.toJson())
        }

        tool(
            "proroom_backup_list",
            "List all stored backups with size and creation time.",
            LinkedHashMap()
        ) {
            val list = backups.list()
            J.obj(
                "ok" to true,
                "count" to list.size,
                "backups" to J.arr(list.map { it.toJson() }),
                "storage" to proroot.backupsDir.absolutePath
            )
        }

        tool(
            "proroom_backup_delete",
            "Delete a stored backup by id.",
            linkedMapOf("backup_id" to str("Backup id from proroom_backup_list")),
            listOf("backup_id")
        ) { a ->
            val id = a.jstr("backup_id") ?: throw RpcError(-32602, "backup_id required")
            J.obj("ok" to backups.delete(id), "backup_id" to id)
        }

        tool(
            "proroom_backup_restore",
            "Restore a backup into a system, replacing its current content. " +
                "By default the current content is snapshotted first so a failed restore can be undone.",
            linkedMapOf(
                "backup_id" to str("Backup id from proroom_backup_list"),
                "system" to str("Target system name (created if missing)"),
                "snapshot" to bool("Snapshot current content before restoring", true)
            ),
            listOf("backup_id")
        ) { a ->
            val id = a.jstr("backup_id") ?: throw RpcError(-32602, "backup_id required")
            val info = backups.get(id) ?: throw RpcError(-32602, "backup '$id' not found")
            val target = a.jstr("system") ?: info.system.ifBlank { Config.resolveSystem(ctx, null) }
            val restored = backups.restore(id, target, a.jbool("snapshot", true))
            J.obj("ok" to true, "restored" to restored.name, "backup_id" to id, "system" to systemJson(target))
        }

        tool(
            "proroom_export",
            "Export a live system (or an existing backup) as a portable .tar.gz to a device path. " +
                "Default destination is the app external files dir. " +
                "For /sdcard/Download the app needs 'All files access'.",
            linkedMapOf(
                "system" to str("System to export (ignored when backup_id is set)"),
                "backup_id" to str("Export an existing backup instead of a live system"),
                "dest_path" to str("Destination file or directory, e.g. /sdcard/Download/ubuntu.tar.gz")
            )
        ) { a ->
            val backupId = a.jstr("backup_id")
            val dest = a.jstr("dest_path")
            val file = if (backupId != null) {
                backups.exportBackup(backupId, dest)
            } else {
                backups.export(systemArg(a), dest)
            }
            J.obj(
                "ok" to true,
                "path" to file.absolutePath,
                "size_bytes" to file.length(),
                "size_text" to RootfsManager.human(file.length()),
                "hint" to "copy this file off-device with adb pull or a file manager"
            )
        }

        tool(
            "proroom_import",
            "Import a .tar.gz rootfs from a device path as a new system. " +
                "The archive may come from proroom_export, another device, or a downloaded Ubuntu base image.",
            linkedMapOf(
                "archive_path" to str("Absolute device path to the .tar.gz, e.g. /sdcard/Download/ubuntu.tar.gz"),
                "name" to str("Name of the new system"),
                "overwrite" to bool("Replace the system if it already exists", false)
            ),
            listOf("archive_path", "name")
        ) { a ->
            val path = a.jstr("archive_path") ?: throw RpcError(-32602, "archive_path required")
            val name = a.jstr("name") ?: throw RpcError(-32602, "name required")
            val info = backups.importArchive(path, name, a.jbool("overwrite", false))
            J.obj("ok" to true, "system" to systemJson(info.name))
        }

        tool(
            "proroom_pull",
            "Copy a file from the guest to a device path (export a single file). " +
                "Useful to retrieve logs, build artifacts or configs without a backup.",
            linkedMapOf(
                "guest_path" to str("Source path inside the guest"),
                "dest_path" to str("Destination device path (file or directory)"),
                "system" to str("Target system")
            ),
            listOf("guest_path")
        ) { a ->
            val sys = systemArg(a)
            val src = fs.resolve(sys, a.jstr("guest_path") ?: throw RpcError(-32602, "guest_path required"))
            if (!src.isFile) throw RpcError(-32602, "not a file: ${a.jstr("guest_path")}")
            val destArg = a.jstr("dest_path")
            val dest = if (destArg.isNullOrBlank()) {
                File(backups.defaultExportDir(), src.name)
            } else {
                val d = File(destArg)
                if (d.isDirectory || destArg.endsWith("/")) File(d, src.name) else d
            }
            dest.parentFile?.mkdirs()
            src.copyTo(dest, overwrite = true)
            J.obj("ok" to true, "path" to dest.absolutePath, "size_bytes" to dest.length())
        }

        tool(
            "proroom_push",
            "Copy a device file into the guest filesystem (single file import).",
            linkedMapOf(
                "source_path" to str("Source device path"),
                "guest_path" to str("Destination path inside the guest"),
                "system" to str("Target system"),
                "mode" to str("Octal mode to apply, e.g. 0644")
            ),
            listOf("source_path", "guest_path")
        ) { a ->
            val sys = systemArg(a)
            val src = File(a.jstr("source_path") ?: throw RpcError(-32602, "source_path required"))
            if (!src.isFile) throw RpcError(-32602, "not a file: ${src.absolutePath}")
            val mode = a.jstr("mode")?.let { parseMode(it) }
            val written = fs.writeBytes(sys, a.jstr("guest_path") ?: throw RpcError(-32602, "guest_path required"), src.readBytes(), mode)
            J.obj("ok" to true, "bytes_written" to written, "system" to sys)
        }
    }

    // --------------------------------------------------------------- meta tools

    private fun registerMetaTools() {
        tool(
            "proroom_network",
            "Local IP addresses and the exact MCP endpoint URL to configure in an AI client.",
            LinkedHashMap()
        ) {
            val ips = SysInfo.localIps()
            J.obj(
                "ok" to true,
                "ips" to J.arr(ips),
                "port" to Config.mcpPort(ctx),
                "mcp_url" to mcpUrl(),
                "health_url" to "http://${ips.firstOrNull() ?: "127.0.0.1"}:${Config.mcpPort(ctx)}/health",
                "token_required" to Config.mcpToken(ctx).isNotEmpty(),
                "adb_hint" to "alternatively: adb forward tcp:${Config.mcpPort(ctx)} tcp:${Config.mcpPort(ctx)} then use http://127.0.0.1:${Config.mcpPort(ctx)}/mcp"
            )
        }

        tool(
            "proroom_config_get",
            "Read runtime configuration (port, token presence, default system, autostart, binds). Secrets are never returned.",
            LinkedHashMap()
        ) {
            J.obj(
                "ok" to true,
                "port" to Config.mcpPort(ctx),
                "token_set" to Config.mcpToken(ctx).isNotEmpty(),
                "bind_lan" to Config.mcpBindLan(ctx),
                "autostart" to Config.mcpAutoStart(ctx),
                "default_system" to Config.defaultSystem(ctx),
                "binds" to J.arr(Config.binds(ctx)),
                "proroot_verbose" to Config.prorootVerbose(ctx),
                "app_version" to appVersion(),
                "sdk_int" to Build.VERSION.SDK_INT
            )
        }

        tool(
            "proroom_config_set",
            "Update runtime configuration without rebuilding the app. Changing port/token/lan requires restarting " +
                "the MCP service; binds/verbose take effect on the next exec. The response tells you the new state.",
            linkedMapOf(
                "port" to int("New TCP port (1024-65535)"),
                "token" to str("Bearer token; empty string disables auth"),
                "default_system" to str("Default system name"),
                "bind_lan" to bool("Listen on all interfaces (true) or loopback only"),
                "autostart" to bool("Start MCP service when the app launches"),
                "binds" to J.prop("array", "Bind list, one host:guest entry per item; bare paths are expanded to host:host"),
                "proroot_verbose" to bool("Enable PROROOT_VERBOSE=1 logging for the next exec")
            )
        ) { a ->
            if (a.has("port")) Config.setMcpPort(ctx, a.jint("port", Config.mcpPort(ctx)))
            if (a.has("token")) Config.setMcpToken(ctx, a.jstr("token", ""))
            if (a.has("default_system")) Config.setDefaultSystem(ctx, a.jstr("default_system", ""))
            if (a.has("bind_lan")) Config.setMcpBindLan(ctx, a.jbool("bind_lan", true))
            if (a.has("autostart")) Config.setMcpAutoStart(ctx, a.jbool("autostart", true))
            if (a.has("proroot_verbose")) Config.setProrootVerbose(ctx, a.jbool("proroot_verbose", false))
            a.optJSONArray("binds")?.let { arr ->
                val list = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i, "").trim()
                    if (v.isNotEmpty()) list.add(v)
                }
                Config.setBinds(ctx, list)
            }
            J.obj(
                "ok" to true,
                "port" to Config.mcpPort(ctx),
                "token_set" to Config.mcpToken(ctx).isNotEmpty(),
                "bind_lan" to Config.mcpBindLan(ctx),
                "default_system" to Config.defaultSystem(ctx),
                "binds" to J.arr(Config.binds(ctx)),
                "binds_resolved" to J.arr(proroot.resolveBinds()),
                "proroot_verbose" to Config.prorootVerbose(ctx),
                "note" to "restart the MCP service for port/token/lan changes; binds/verbose apply to the next exec"
            )
        }

        tool(
            "proroom_launcher_inspect",
            "Show the exact argv, resolved binds, environment and native binary hashes used by the next exec. " +
                "Use this when a guest command fails before it starts.",
            linkedMapOf(
                "system" to str("Target system; defaults to the configured default"),
                "command" to str("Command that would be executed", "true"),
                "workdir" to str("Guest working directory", "/root")
            )
        ) { a ->
            val sys = systemArg(a)
            val cmd = a.jstr("command") ?: "true"
            val wd = a.jstr("workdir") ?: "/root"
            val env = proroot.buildEnvironment()
            val envOut = JSONObject()
            for (k in listOf("PATH", "HOME", "LANG", "LC_ALL", "TERM", "TMPDIR", "PROROOT_TMP_DIR", "PROROOT_VERBOSE")) {
                envOut.put(k, env[k] ?: "")
            }
            J.obj(
                "ok" to true,
                "system" to sys,
                "rootfs" to proroot.systemDir(sys).absolutePath,
                "launcher" to proroot.launcher.absolutePath,
                "argv" to J.arr(proroot.buildCommand(sys, cmd, wd)),
                "binds_raw" to J.arr(Config.binds(ctx)),
                "binds_resolved" to J.arr(proroot.resolveBinds()),
                "workdir" to wd,
                "env" to envOut,
                "libs" to J.arr(proroot.libInfo().map {
                    J.obj("name" to it.name, "size" to it.size, "sha256" to it.sha256)
                })
            )
        }

        tool(
            "proroom_logs",
            "Read the in-app diagnostic log (native runtime errors, tool failures).",
            linkedMapOf(
                "lines" to int("Number of trailing lines", 200),
                "level" to J.prop("string", "Filter: D, I, W, E", enum = listOf("D", "I", "W", "E")),
                "clear" to bool("Clear the log after reading", false)
            )
        ) { a ->
            val lines = a.jint("lines", 200).coerceIn(1, 1000)
            val level = a.jstr("level")
            val text = AppLog.dump(lines, level)
            if (a.jbool("clear", false)) AppLog.clear()
            J.obj("ok" to true, "lines" to text.lines().size, "log" to text)
        }

        tool(
            "proroom_verify_backup",
            "Verify a backup archive can be read and contains a bootable rootfs (without restoring it).",
            linkedMapOf("backup_id" to str("Backup id")),
            listOf("backup_id")
        ) { a ->
            val id = a.jstr("backup_id") ?: throw RpcError(-32602, "backup_id required")
            val info = backups.get(id) ?: throw RpcError(-32602, "backup '$id' not found")
            val file = File(info.file)
            if (!file.isFile) throw RpcError(-32602, "archive missing")
            // Read only the tar index; cheap and does not touch the live system.
            var hasShell = false
            var entries = 0
            java.util.zip.GZIPInputStream(file.inputStream().buffered()).use { gz ->
                org.apache.commons.compress.archivers.tar.TarArchiveInputStream(gz).use { tar ->
                    while (true) {
                        val e = tar.nextEntry ?: break
                        entries++
                        if (e.name == "bin/sh" || e.name == "./bin/sh") hasShell = true
                    }
                }
            }
            J.obj(
                "ok" to hasShell,
                "backup_id" to id,
                "entries" to entries,
                "has_shell" to hasShell,
                "size_text" to RootfsManager.human(file.length()),
                "message" to if (hasShell) "archive looks restorable" else "archive does not contain /bin/sh"
            )
        }
    }
}
