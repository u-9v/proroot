package io.proroom.app.core

import android.content.Context

/**
 * Runtime configuration. Everything lives in a private SharedPreferences file,
 * so nothing sensitive is ever written into the repository.
 */
object Config {

    const val DEFAULT_PORT = 8765
    const val DEFAULT_SYSTEM = "ubuntu"

    /**
     * Default bind list for the proroot launcher.
     *
     * The launcher shipped inside proroom only accepts the explicit
     * "host:guest" form and rejects a bare host path with
     * "[proroot] bad bind format (expected host:guest)". Keep the defaults in
     * the canonical form; Proroot.resolveBinds() also expands bare entries so
     * an older preference or a manual config_set can never brick the guest.
     */
    const val DEFAULT_BINDS = "/dev:/dev\n/proc:/proc\n/sys:/sys"

    private const val PREFS = "proroom_config"

    private fun p(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun mcpPort(ctx: Context): Int {
        val v = p(ctx).getInt("mcp_port", DEFAULT_PORT)
        return if (v in 1024..65535) v else DEFAULT_PORT
    }

    fun setMcpPort(ctx: Context, port: Int) {
        p(ctx).edit().putInt("mcp_port", port.coerceIn(1024, 65535)).apply()
    }

    fun mcpToken(ctx: Context): String = p(ctx).getString("mcp_token", "") ?: ""

    fun setMcpToken(ctx: Context, token: String) {
        p(ctx).edit().putString("mcp_token", token.trim()).apply()
    }

    fun mcpBindLan(ctx: Context): Boolean = p(ctx).getBoolean("mcp_lan", true)

    fun setMcpBindLan(ctx: Context, value: Boolean) {
        p(ctx).edit().putBoolean("mcp_lan", value).apply()
    }

    fun mcpAutoStart(ctx: Context): Boolean = p(ctx).getBoolean("mcp_autostart", true)

    fun setMcpAutoStart(ctx: Context, value: Boolean) {
        p(ctx).edit().putBoolean("mcp_autostart", value).apply()
    }

    fun defaultSystem(ctx: Context): String =
        p(ctx).getString("default_system", DEFAULT_SYSTEM) ?: DEFAULT_SYSTEM

    fun setDefaultSystem(ctx: Context, name: String) {
        p(ctx).edit().putString("default_system", name).apply()
    }

    /** Bind list passed to the proroot launcher, one "host:guest" entry per line. */
    fun binds(ctx: Context): List<String> {
        val raw = p(ctx).getString("binds", DEFAULT_BINDS) ?: DEFAULT_BINDS
        return raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun setBinds(ctx: Context, binds: List<String>) {
        val cleaned = binds.map { it.trim() }.filter { it.isNotEmpty() }
        p(ctx).edit().putString("binds", cleaned.joinToString("\n")).apply()
    }

    fun resetBinds(ctx: Context) {
        p(ctx).edit().remove("binds").apply()
    }

    /** Turn on PROROOT_VERBOSE=1 for the next exec (writes proroot-verbose.log). */
    fun prorootVerbose(ctx: Context): Boolean = p(ctx).getBoolean("proroot_verbose", false)

    fun setProrootVerbose(ctx: Context, value: Boolean) {
        p(ctx).edit().putBoolean("proroot_verbose", value).apply()
    }

    fun termFontSize(ctx: Context): Int = p(ctx).getInt("term_font", 14).coerceIn(9, 28)

    fun setTermFontSize(ctx: Context, size: Int) {
        p(ctx).edit().putInt("term_font", size.coerceIn(9, 28)).apply()
    }

    /** Resolve a system name, falling back to the configured default or the first installed one. */
    fun resolveSystem(ctx: Context, requested: String?): String {
        if (!requested.isNullOrBlank()) return requested
        val def = defaultSystem(ctx)
        if (def.isNotBlank()) return def
        return Proroot(ctx).listSystems().map { it.name }.firstOrNull() ?: DEFAULT_SYSTEM
    }
}
