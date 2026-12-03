package io.proroom.app.core

import android.content.Context

/**
 * Runtime configuration. Everything lives in a private SharedPreferences file,
 * so nothing sensitive is ever written into the repository.
 */
object Config {

    const val DEFAULT_PORT = 8765
    const val DEFAULT_SYSTEM = "ubuntu"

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
