package io.proroom.app.mcp

import org.json.JSONArray
import org.json.JSONObject

/** Small JSON helpers that treat explicit nulls as absent. */
object J {

    fun JSONObject.str(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val v = optString(key, "")
        return v.ifEmpty { null }
    }

    fun JSONObject.str(key: String, def: String): String = str(key) ?: def

    fun JSONObject.int(key: String, def: Int): Int {
        if (!has(key) || isNull(key)) return def
        return optInt(key, def)
    }

    fun JSONObject.long(key: String, def: Long): Long {
        if (!has(key) || isNull(key)) return def
        return optLong(key, def)
    }

    fun JSONObject.bool(key: String, def: Boolean): Boolean {
        if (!has(key) || isNull(key)) return def
        return optBoolean(key, def)
    }

    fun JSONObject.obj(key: String): JSONObject? = if (has(key) && !isNull(key)) optJSONObject(key) else null

    fun JSONObject.arr(key: String): JSONArray? = if (has(key) && !isNull(key)) optJSONArray(key) else null

    fun stringMap(o: JSONObject, key: String): Map<String, String> {
        val src = o.obj(key) ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        val it = src.keys()
        while (it.hasNext()) {
            val k = it.next()
            out[k] = src.optString(k, "")
        }
        return out
    }

    fun obj(vararg pairs: Pair<String, Any?>): JSONObject = JSONObject().apply {
        for ((k, v) in pairs) put(k, v ?: JSONObject.NULL)
    }

    fun arr(items: List<Any?>): JSONArray = JSONArray().apply { items.forEach { put(it ?: JSONObject.NULL) } }

    fun prop(type: String, description: String, enum: List<String>? = null, default: Any? = null): JSONObject =
        JSONObject().apply {
            put("type", type)
            put("description", description)
            if (enum != null) put("enum", JSONArray(enum))
            if (default != null) put("default", default)
        }

    fun schema(props: LinkedHashMap<String, JSONObject>, required: List<String> = emptyList()): JSONObject =
        JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply { props.forEach { (k, v) -> put(k, v) } })
            if (required.isNotEmpty()) put("required", JSONArray(required))
            put("additionalProperties", false)
        }
}

// Top-level extensions so call sites read naturally: args.jstr("name")
fun JSONObject.jstr(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val v = optString(key, "")
    return v.ifEmpty { null }
}

fun JSONObject.jstr(key: String, def: String): String = jstr(key) ?: def

fun JSONObject.jint(key: String, def: Int): Int = if (!has(key) || isNull(key)) def else optInt(key, def)

fun JSONObject.jlong(key: String, def: Long): Long = if (!has(key) || isNull(key)) def else optLong(key, def)

fun JSONObject.jbool(key: String, def: Boolean): Boolean = if (!has(key) || isNull(key)) def else optBoolean(key, def)

fun JSONObject.jobj(key: String): JSONObject? = if (has(key) && !isNull(key)) optJSONObject(key) else null
