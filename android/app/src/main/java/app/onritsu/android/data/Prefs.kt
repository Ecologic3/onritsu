package app.onritsu.android.data

import android.content.Context
import android.content.SharedPreferences

class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("onritsu_prefs", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = sp.getString("server_url", "") ?: ""
        set(value) = sp.edit().putString("server_url", value.trim().trimEnd('/')).apply()

    var bearerToken: String?
        get() = sp.getString("bearer_token", null)
        set(value) = sp.edit().putString("bearer_token", value).apply()

    var username: String?
        get() = sp.getString("username", null)
        set(value) = sp.edit().putString("username", value).apply()

    var userRole: String?
        get() = sp.getString("user_role", null)
        set(value) = sp.edit().putString("user_role", value).apply()

    var streamQuality: String
        get() = sp.getString("stream_quality", "original") ?: "original"
        set(value) = sp.edit().putString("stream_quality", value).apply()

    var evenVolume: Boolean
        get() = sp.getBoolean("even_volume", true)
        set(value) = sp.edit().putBoolean("even_volume", value).apply()

    var playbackSpeed: Float
        get() = sp.getFloat("playback_speed", 1.0f)
        set(value) = sp.edit().putFloat("playback_speed", value).apply()

    var crossfadeSecs: Int
        get() = sp.getInt("crossfade_secs", 0)
        set(value) = sp.edit().putInt("crossfade_secs", value.coerceIn(0, 12)).apply()

    var eqEnabled: Boolean
        get() = sp.getBoolean("eq_enabled", false)
        set(value) = sp.edit().putBoolean("eq_enabled", value).apply()

    var eqBandLevelsMb: List<Int>
        get() = (sp.getString("eq_bands", "") ?: "")
            .split(',')
            .mapNotNull { it.toIntOrNull() }
        set(value) = sp.edit().putString("eq_bands", value.joinToString(",")).apply()

    var allowLrclib: Boolean
        get() = sp.getBoolean("allow_lrclib", false)
        set(value) = sp.edit().putBoolean("allow_lrclib", value).apply()

    var discordRpcEnabled: Boolean
        get() = sp.getBoolean("discord_rpc_enabled", false)
        set(value) = sp.edit().putBoolean("discord_rpc_enabled", value).apply()

    var discordAppId: String
        get() = sp.getString("discord_app_id", "") ?: ""
        set(value) = sp.edit().putString("discord_app_id", value.trim()).apply()

    var localFolderUris: Set<String>
        get() = sp.getStringSet("local_folder_uris", emptySet())?.toSet() ?: emptySet()
        set(value) = sp.edit().putStringSet("local_folder_uris", value).apply()

    fun clearServerSession() {
        sp.edit()
            .remove("bearer_token")
            .remove("username")
            .remove("user_role")
            .apply()
    }
}
