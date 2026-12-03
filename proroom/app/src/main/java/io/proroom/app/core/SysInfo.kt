package io.proroom.app.core

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

object SysInfo {

    fun deviceJson(ctx: Context): JSONObject = JSONObject().apply {
        put("manufacturer", Build.MANUFACTURER)
        put("model", Build.MODEL)
        put("android_release", Build.VERSION.RELEASE)
        put("sdk_int", Build.VERSION.SDK_INT)
        put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
        put("primary_abi", Build.SUPPORTED_ABIS.firstOrNull() ?: "")
    }

    fun localIps(): List<String> {
        val out = ArrayList<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress ?: continue
                        if (!host.startsWith("169.254.")) out.add(host)
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return out.distinct()
    }
}

/**
 * Self-checks that tell an AI agent (or the user) why something is not working.
 */
class Diagnostics(private val ctx: Context) {

    private val proroot = Proroot(ctx)

    fun run(system: String?): JSONObject {
        val sys = Config.resolveSystem(ctx, system)
        val checks = JSONArray()
        val suggestions = ArrayList<String>()
        var critical = 0

        fun check(name: String, ok: Boolean, detail: String, hint: String? = null, fatal: Boolean = false) {
            checks.put(JSONObject().apply {
                put("check", name)
                put("ok", ok)
                put("detail", detail)
                if (hint != null) put("hint", hint)
            })
            if (!ok) {
                if (fatal) critical++
                if (hint != null && !suggestions.contains(hint)) suggestions.add(hint)
            }
        }

        check("abi", Build.SUPPORTED_ABIS.contains("arm64-v8a"), Build.SUPPORTED_ABIS.joinToString(), "proroot only ships arm64-v8a binaries; this device is not supported", fatal = true)

        val missing = proroot.missingLibs()
        check(
            "runtime_libs", missing.isEmpty(),
            if (missing.isEmpty()) "all 5 proroot components present in ${proroot.nativeDir}" else "missing: ${missing.joinToString()}",
            if (missing.isEmpty()) null else "Reinstall the APK; the native libraries were not packaged",
            fatal = true
        )

        check(
            "runtime_executable", proroot.launcher.canExecute(),
            "launcher=${proroot.launcher.absolutePath} executable=${proroot.launcher.canExecute()}",
            if (proroot.launcher.canExecute()) null else "The APK must be built with extractNativeLibs=true; reinstall the official build",
            fatal = true
        )

        val dir = proroot.systemDir(sys)
        val installed = dir.isDirectory && File(dir, "bin/sh").exists()
        check("system_installed", installed, "system=$sys path=${dir.absolutePath}",
            if (installed) null else "Call proroom_install_system to install a rootfs", fatal = true)

        if (installed) {
            val r = proroot.runOnce(sys, "cat /etc/os-release 2>/dev/null | head -n 2; echo; id -u; echo \$PATH", 25_000)
            val binds = proroot.resolveBinds().joinToString(", ")
            check(
                "guest_shell", r.exitCode == 0 && r.output.isNotBlank(),
                "exit=${r.exitCode} out=${r.output.trim().replace("\n", " | ").take(300)} | binds=$binds",
                if (r.exitCode == 0) null
                else "The guest cannot start. binds=$binds. Call proroom_launcher_inspect for the exact argv, " +
                    "or fix with proroom_config_set {\"binds\":[\"/dev:/dev\",\"/proc:/proc\",\"/sys:/sys\"]}; " +
                    "see proroom_logs for loader errors",
                fatal = true
            )
            check("resolv_conf", File(dir, "etc/resolv.conf").isFile, "etc/resolv.conf")
            if (!File(dir, "etc/resolv.conf").isFile) {
                suggestions.add("Network may not resolve inside the guest; write /etc/resolv.conf with nameserver 1.1.1.1")
            }
        }

        val free = proroot.diskFree()
        check("disk_space", free > 200L * 1024 * 1024, "${RootfsManager.human(free)} free",
            if (free > 200L * 1024 * 1024) null else "Low storage: delete old backups or unused systems")

        val port = Config.mcpPort(ctx)
        check("mcp_endpoint", true, "http://${SysInfo.localIps().firstOrNull() ?: "127.0.0.1"}:$port/mcp")

        val recentErrors = AppLog.dump(120).lines().filter { it.contains(" E/") }.takeLast(8)
        check("recent_errors", recentErrors.isEmpty(), if (recentErrors.isEmpty()) "no errors in log" else recentErrors.joinToString("\n"))

        val systems = proroot.listSystems()
        return JSONObject().apply {
            put("ok", critical == 0)
            put("system", sys)
            put("installed_systems", systems.size)
            put("checks", checks)
            put("suggestions", JSONArray(suggestions))
        }
    }
}
