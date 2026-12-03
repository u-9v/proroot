package io.proroom.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import io.proroom.app.core.AppLog
import io.proroom.app.core.Config
import io.proroom.app.core.SysInfo
import io.proroom.app.mcp.McpServer
import io.proroom.app.mcp.McpTools
import io.proroom.app.ui.MainActivity

/**
 * Foreground service that keeps the MCP endpoint alive while the user is doing
 * something else on the phone. Android kills plain background sockets quickly,
 * so a foreground service (with a low priority notification) is required.
 */
class McpService : Service() {

    companion object {
        private const val CHANNEL_ID = "proroom_mcp"
        private const val NOTIF_ID = 4211

        @Volatile
        var lastError: String? = null
            private set

        @Volatile
        private var active = false

        fun isRunning(): Boolean = active

        fun start(ctx: Context) {
            val intent = Intent(ctx, McpService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(intent)
                } else {
                    ctx.startService(intent)
                }
            } catch (t: Throwable) {
                lastError = t.message
                AppLog.e("Service", "cannot start", t)
            }
        }

        fun stop(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, McpService::class.java))
            } catch (_: Throwable) {
            }
        }

        fun restart(ctx: Context) {
            stop(ctx)
            start(ctx)
        }

        fun url(): String {
            val ctx = appContext ?: return "http://127.0.0.1:8765/mcp"
            val ip = SysInfo.localIps().firstOrNull() ?: "127.0.0.1"
            return "http://$ip:${Config.mcpPort(ctx)}/mcp"
        }

        @Volatile
        var appContext: Context? = null
            private set
    }

    private var server: McpServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        appContext = applicationContext
        AppLog.init(applicationContext)
        ensureChannel()
        goForeground("starting…")
        startServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (server == null || !(server?.isRunning() ?: false)) {
            startServer()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            server?.stop()
        } catch (_: Throwable) {
        }
        server = null
        active = false
        AppLog.i("Service", "MCP service stopped")
        super.onDestroy()
    }

    private fun startServer() {
        try {
            val port = Config.mcpPort(applicationContext)
            val token = Config.mcpToken(applicationContext)
            val lan = Config.mcpBindLan(applicationContext)
            val tools = McpTools(applicationContext)
            val version = try {
                packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.0"
            } catch (_: Throwable) {
                "1.0.0"
            }
            val s = McpServer(
                port = port,
                token = token,
                bindLan = lan,
                serverName = "proroom",
                serverVersion = version,
                instructions = INSTRUCTIONS,
                dispatcher = { name, args -> tools.dispatch(name, args) }
            )
            s.start()
            server = s
            active = true
            lastError = null
            AppLog.i("Service", "MCP listening on ${if (lan) "0.0.0.0" else "127.0.0.1"}:$port")
            goForeground("listening on port $port")
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            active = false
            AppLog.e("Service", "cannot start MCP server", t)
            goForeground("failed: ${lastError}")
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(CHANNEL_ID, "proroom MCP", NotificationManager.IMPORTANCE_LOW)
                ch.description = "Keeps the MCP endpoint reachable"
                ch.setShowBadge(false)
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun goForeground(text: String) {
        val notif = buildNotification(text)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (t: Throwable) {
            AppLog.e("Service", "startForeground failed", t)
        }
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("proroom")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification(text))
        } catch (_: Throwable) {
        }
    }
}

private const val INSTRUCTIONS = """
proroom turns this Android device into a rootless Linux host that you control.

Workflow:
1. proroom_status — check runtime readiness and which systems exist.
2. If no system is installed: proroom_install_system (preset "ubuntu", takes minutes).
3. proroom_diagnostics — if anything fails, this tells you exactly what is broken.
4. proroom_exec — run any shell command in the guest as fake root. This is your main tool:
   apt-get, systemctl is unavailable (no systemd), use service scripts or direct daemons,
   pip/npm/git all work against the real network.
5. proroom_exec_start + proroom_job_output for long builds; proroom_job_kill to stop them.

Data safety:
- proroom_backup_create before risky changes; proroom_backup_restore to roll back.
- proroom_export / proroom_import move whole systems between devices as .tar.gz.
- proroom_fs_* read and write any file inside the guest without spawning a shell.

Rules that keep the device healthy:
- Everything is scoped to the guest rootfs; you cannot damage the Android system itself.
- Commands run as uid 0 inside the guest but the guest is unprivileged: mount, kernel modules,
  and /proc/sys writes are not available. Prefer user-space solutions.
- Long installs should use wait=false plus proroom_progress to avoid client timeouts.
"""
