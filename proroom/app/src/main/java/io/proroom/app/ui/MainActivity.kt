package io.proroom.app.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import io.proroom.app.McpService
import io.proroom.app.core.AppLog
import io.proroom.app.core.BackupManager
import io.proroom.app.core.Config
import io.proroom.app.core.FsApi
import io.proroom.app.core.JobManager
import io.proroom.app.core.ProgressCenter
import io.proroom.app.core.Proroot
import io.proroom.app.core.RootfsManager
import io.proroom.app.core.SysInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var proroot: Proroot
    private lateinit var rootfs: RootfsManager
    private lateinit var backups: BackupManager
    private lateinit var fs: FsApi
    private val bg = Executors.newCachedThreadPool()

    @Volatile
    private var lastPicked: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(applicationContext)
        proroot = Proroot(applicationContext)
        rootfs = RootfsManager(applicationContext)
        backups = BackupManager(applicationContext)
        fs = FsApi(applicationContext)

        webView = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(Color.parseColor("#0B0F14"))
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                cacheMode = WebSettings.LOAD_NO_CACHE
                textZoom = 100
            }
            addJavascriptInterface(Bridge(), "ProroomNative")
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(msg: android.webkit.ConsoleMessage?): Boolean {
                    msg?.let { AppLog.d("WebView", "${it.message()} @${it.lineNumber()}") }
                    return true
                }
            }
            webViewClient = WebViewClient()
            loadUrl("file:///android_asset/ui/index.html")
        }
        setContentView(webView)

        if (Config.mcpAutoStart(this) && !McpService.isRunning()) {
            McpService.start(this)
        }
        requestNotificationPermission()
    }

    override fun onResume() {
        super.onResume()
        webView.evaluateJavascript("window.ProroomNative && window.__onResume && window.__onResume()", null)
    }

    override fun onDestroy() {
        try {
            webView.destroy()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            bg.execute {
                try {
                    lastPicked = copyToCache(uri).absolutePath
                } catch (t: Throwable) {
                    lastPicked = "error: ${t.message}"
                }
            }
        }
    }

    private fun copyToCache(uri: Uri): File {
        val name = queryDisplayName(uri) ?: "picked.tar.gz"
        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val dest = File(cacheDir, "picked-${System.currentTimeMillis()}-$safe")
        val input = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("cannot open selected file")
        input.use { src ->
            dest.outputStream().use { output -> src.copyTo(output, 128 * 1024) }
        }
        return dest
    }

    private fun queryDisplayName(uri: Uri): String? {
        var cursor: android.database.Cursor? = null
        return try {
            cursor = contentResolver.query(uri, null, null, null, null)
            if (cursor != null && cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) cursor.getString(idx) else null
            } else null
        } catch (_: Throwable) {
            null
        } finally {
            cursor?.close()
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2001)
        }
    }

    @Suppress("unused")
    private fun openAllFilesSettings() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Throwable) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        }
    }

    inner class Bridge {

        private fun wrap(block: () -> JSONObject): String = try {
            block().toString()
        } catch (t: Throwable) {
            JSONObject().apply {
                put("ok", false)
                put("error", t.message ?: t.javaClass.simpleName)
            }.toString()
        }

        @JavascriptInterface
        fun status(): String = wrap {
            val systems = proroot.listSystems()
            JSONObject().apply {
                put("ok", true)
                put("version", try {
                    packageManager.getPackageInfo(packageName, 0).versionName
                } catch (_: Throwable) {
                    "1.0.0"
                })
                put("device", SysInfo.deviceJson(applicationContext))
                put("runtime_ready", proroot.isRuntimeReady())
                put("missing", JSONArray(proroot.missingLibs()))
                put("default_system", Config.resolveSystem(applicationContext, null))
                put("systems", systems.size)
                put("mcp_running", McpService.isRunning())
                put("mcp_url", if (Config.mcpBindLan(applicationContext))
                    "http://${SysInfo.localIps().firstOrNull() ?: "127.0.0.1"}:${Config.mcpPort(applicationContext)}/mcp"
                else "http://127.0.0.1:${Config.mcpPort(applicationContext)}/mcp")
                put("mcp_error", McpService.lastError ?: JSONObject.NULL)
                put("ips", JSONArray(SysInfo.localIps()))
                put("disk_free", RootfsManager.human(proroot.diskFree()))
                put("all_files", if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager() else true)
                put("term_font", Config.termFontSize(applicationContext))
            }
        }

        @JavascriptInterface
        fun systems(): String = wrap {
            val list = proroot.listSystems()
            JSONObject().apply {
                put("ok", true)
                put("systems", JSONArray().apply {
                    list.forEach {
                        put(JSONObject().apply {
                            put("name", it.name)
                            put("pretty_name", it.prettyName ?: JSONObject.NULL)
                            put("size", RootfsManager.human(it.sizeBytes))
                            put("files", it.fileCount)
                            put("has_shell", it.hasShell)
                        })
                    }
                })
                put("presets", JSONObject().apply { Proroot.PRESETS.forEach { (k, v) -> put(k, v) } })
            }
        }

        @JavascriptInterface
        fun install(name: String, source: String): String = wrap {
            if (proroot.exists(name)) throw IllegalStateException("system '$name' already exists")
            bg.execute {
                try {
                    rootfs.install(name, source)
                } catch (t: Throwable) {
                    AppLog.e("UI", "install failed", t)
                }
            }
            JSONObject().put("ok", true).put("started", true)
        }

        @JavascriptInterface
        fun deleteSystem(name: String): String = wrap {
            bg.execute {
                try {
                    rootfs.delete(name)
                } catch (t: Throwable) {
                    AppLog.e("UI", "delete failed", t)
                }
            }
            JSONObject().put("ok", true).put("started", true)
        }

        @JavascriptInterface
        fun exec(command: String, system: String): String = wrap {
            val sys = Config.resolveSystem(applicationContext, system.takeIf { it.isNotBlank() })
            if (!proroot.exists(sys)) throw IllegalStateException("system '$sys' is not installed")
            val job = JobManager.start(applicationContext, sys, command, "/root", emptyMap(), 900_000)
            JSONObject().put("ok", true).put("job_id", job.id).put("system", sys)
        }

        @JavascriptInterface
        fun jobOutput(jobId: String, offset: Int): String = wrap {
            val job = JobManager.get(jobId) ?: throw IllegalStateException("job not found")
            JSONObject().apply {
                put("ok", true)
                put("status", job.status)
                put("running", job.status == "running")
                put("exit_code", job.exitCode ?: JSONObject.NULL)
                put("output", job.output(offset))
                put("next_offset", job.outputLength())
            }
        }

        @JavascriptInterface
        fun cancelJob(jobId: String): String = wrap {
            JSONObject().put("ok", JobManager.kill(jobId))
        }

        @JavascriptInterface
        fun progress(): String = wrap {
            val t = ProgressCenter.current
            JSONObject().apply {
                put("ok", true)
                put("task", if (t == null) JSONObject.NULL else JSONObject().apply {
                    put("kind", t.kind)
                    put("subject", t.subject)
                    put("message", t.message)
                    put("percent", t.percent)
                    put("running", t.running)
                    put("error", t.error ?: JSONObject.NULL)
                })
            }
        }

        @JavascriptInterface
        fun cancelProgress(): String = wrap {
            rootfs.cancel()
            JSONObject().put("ok", true)
        }

        @JavascriptInterface
        fun backups(): String = wrap {
            val list = backups.list()
            JSONObject().apply {
                put("ok", true)
                put("backups", JSONArray().apply { list.forEach { put(it.toJson()) } })
                put("dir", backups.defaultExportDir().absolutePath)
            }
        }

        @JavascriptInterface
        fun backupCreate(system: String, name: String): String = wrap {
            bg.execute {
                try {
                    backups.create(system, name.ifBlank { null }, null)
                } catch (t: Throwable) {
                    AppLog.e("UI", "backup failed", t)
                }
            }
            JSONObject().put("ok", true).put("started", true)
        }

        @JavascriptInterface
        fun backupRestore(backupId: String, system: String): String = wrap {
            bg.execute {
                try {
                    backups.restore(backupId, system, true)
                } catch (t: Throwable) {
                    AppLog.e("UI", "restore failed", t)
                }
            }
            JSONObject().put("ok", true).put("started", true)
        }

        @JavascriptInterface
        fun backupDelete(backupId: String): String = wrap {
            JSONObject().put("ok", backups.delete(backupId))
        }

        @JavascriptInterface
        fun exportSystem(system: String, dest: String): String = wrap {
            bg.execute {
                try {
                    backups.export(system, dest.ifBlank { null })
                } catch (t: Throwable) {
                    AppLog.e("UI", "export failed", t)
                }
            }
            JSONObject().put("ok", true).put("started", true).put("dest", backups.defaultExportDir().absolutePath)
        }

        @JavascriptInterface
        fun exportBackup(backupId: String, dest: String): String = wrap {
            bg.execute {
                try {
                    backups.exportBackup(backupId, dest.ifBlank { null })
                } catch (t: Throwable) {
                    AppLog.e("UI", "export backup failed", t)
                }
            }
            JSONObject().put("ok", true).put("started", true)
        }

        @JavascriptInterface
        fun importArchive(path: String, name: String): String = wrap {
            bg.execute {
                try {
                    backups.importArchive(path, name, true)
                } catch (t: Throwable) {
                    AppLog.e("UI", "import failed", t)
                }
            }
            JSONObject().put("ok", true).put("started", true)
        }

        @JavascriptInterface
        fun pickFile(): String = wrap {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            startActivityForResult(intent, REQ_PICK)
            JSONObject().put("ok", true)
        }

        @JavascriptInterface
        fun lastPickedFile(): String = wrap {
            JSONObject().put("ok", true).put("path", lastPicked)
        }

        @JavascriptInterface
        fun clearPickedFile(): String = wrap {
            lastPicked = ""
            JSONObject().put("ok", true)
        }

        @JavascriptInterface
        fun config(): String = wrap {
            JSONObject().apply {
                put("ok", true)
                put("port", Config.mcpPort(applicationContext))
                put("token_set", Config.mcpToken(applicationContext).isNotEmpty())
                put("bind_lan", Config.mcpBindLan(applicationContext))
                put("autostart", Config.mcpAutoStart(applicationContext))
                put("default_system", Config.defaultSystem(applicationContext))
                put("term_font", Config.termFontSize(applicationContext))
            }
        }

        @JavascriptInterface
        fun setConfig(json: String): String = wrap {
            val o = JSONObject(json)
            if (o.has("port")) Config.setMcpPort(applicationContext, o.optInt("port", Config.mcpPort(applicationContext)))
            if (o.has("token")) Config.setMcpToken(applicationContext, o.optString("token", ""))
            if (o.has("bind_lan")) Config.setMcpBindLan(applicationContext, o.optBoolean("bind_lan", true))
            if (o.has("autostart")) Config.setMcpAutoStart(applicationContext, o.optBoolean("autostart", true))
            if (o.has("default_system")) Config.setDefaultSystem(applicationContext, o.optString("default_system", ""))
            if (o.has("term_font")) Config.setTermFontSize(applicationContext, o.optInt("term_font", 14))
            JSONObject().put("ok", true).put("restart_needed", o.has("port") || o.has("token") || o.has("bind_lan"))
        }

        @JavascriptInterface
        fun startMcp(): String = wrap {
            McpService.start(applicationContext)
            JSONObject().put("ok", true)
        }

        @JavascriptInterface
        fun stopMcp(): String = wrap {
            McpService.stop(applicationContext)
            JSONObject().put("ok", true)
        }

        @JavascriptInterface
        fun logs(lines: Int): String = wrap {
            JSONObject().put("ok", true).put("log", AppLog.dump(lines.coerceIn(10, 1000)))
        }

        @JavascriptInterface
        fun clearLogs(): String = wrap {
            AppLog.clear()
            JSONObject().put("ok", true)
        }

        @JavascriptInterface
        fun openAllFiles(): String = wrap {
            openAllFilesSettings()
            JSONObject().put("ok", true)
        }

        @JavascriptInterface
        fun fsList(system: String, path: String): String = wrap {
            val sys = Config.resolveSystem(applicationContext, system.takeIf { it.isNotBlank() })
            fs.list(sys, path, true).put("ok", true)
        }

        @JavascriptInterface
        fun fsRead(system: String, path: String): String = wrap {
            val sys = Config.resolveSystem(applicationContext, system.takeIf { it.isNotBlank() })
            JSONObject().put("ok", true).put("content", fs.readText(sys, path)).put("path", path)
        }

        @JavascriptInterface
        fun setDefaultSystem(name: String): String = wrap {
            Config.setDefaultSystem(applicationContext, name)
            JSONObject().put("ok", true).put("default_system", name)
        }

        @JavascriptInterface
        fun copy(text: String): String = wrap {
            val cm = getSystemService(android.content.ClipboardManager::class.java)
            cm.setPrimaryClip(android.content.ClipData.newPlainText("proroom", text))
            JSONObject().put("ok", true)
        }
    }

    companion object {
        private const val REQ_PICK = 1001
    }
}
