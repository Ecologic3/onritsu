package app.onritsu.android.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("onritsu_prefs", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = sp.getString("server_url", "") ?: ""
        set(value) = sp.edit().putString("server_url", value.trim().trimEnd('/')).apply()

    private val tokenLock = Any()

    @Volatile
    private var tokenLoaded = false

    @Volatile
    private var cachedToken: String? = null

    /** Kept in memory after the first read, because the Keystore is far too slow for every request. */
    var bearerToken: String?
        get() {
            if (tokenLoaded) return cachedToken
            return synchronized(tokenLock) {
                if (!tokenLoaded) {
                    cachedToken = loadToken()
                    tokenLoaded = true
                }
                cachedToken
            }
        }
        set(value) = synchronized(tokenLock) {
            storeToken(value)
            cachedToken = value?.takeIf { it.isNotBlank() }
            tokenLoaded = true
        }

    private fun loadToken(): String? {
        val enc = sp.getString("bearer_token_enc", null)
        if (!enc.isNullOrBlank()) {
            return decryptToken(enc)
        }
        // Migrate any legacy plaintext token into Android Keystore encryption.
        val legacy = sp.getString("bearer_token", null)
        if (legacy.isNullOrBlank()) return null
        storeToken(legacy)
        return legacy
    }

    private fun storeToken(value: String?) {
        if (value.isNullOrBlank()) {
            sp.edit().remove("bearer_token_enc").remove("bearer_token").apply()
            return
        }
        val encrypted = encryptToken(value)
        if (encrypted != null) {
            sp.edit()
                .putString("bearer_token_enc", encrypted)
                .remove("bearer_token")
                .apply()
        } else {
            sp.edit()
                .putString("bearer_token", value)
                .remove("bearer_token_enc")
                .apply()
        }
    }

    var username: String?
        get() = sp.getString("username", null)
        set(value) = sp.edit().putString("username", value).apply()

    var userRole: String?
        get() = sp.getString("user_role", null)
        set(value) = sp.edit().putString("user_role", value).apply()

    /** Tells the server from others when its address changes. */
    var serverId: String?
        get() = sp.getString("server_id", null)
        set(value) = sp.edit().putString("server_id", value).apply()

    /** Server and user of the last sign-in. Stays after a disconnect to recognise the same account. */
    var lastAccount: String?
        get() = sp.getString("last_account", null)
        set(value) = sp.edit().putString("last_account", value).apply()

    var streamQuality: String
        get() = sp.getString("stream_quality", "original") ?: "original"
        set(value) = sp.edit().putString("stream_quality", value).apply()

    var evenVolume: Boolean
        get() = sp.getBoolean(KEY_EVEN_VOLUME, true)
        set(value) = sp.edit().putBoolean(KEY_EVEN_VOLUME, value).apply()

    /** 0 is off. */
    var crossfadeSecs: Int
        get() = sp.getInt("crossfade_secs", 0).coerceIn(0, 12)
        set(value) = sp.edit().putInt("crossfade_secs", value.coerceIn(0, 12)).apply()

    var playbackSpeed: Float
        get() = sp.getFloat("playback_speed", 1.0f).coerceIn(0.5f, 2.0f)
        set(value) = sp.edit().putFloat("playback_speed", value.coerceIn(0.5f, 2.0f)).apply()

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

    var discordCovers: Boolean
        get() = sp.getBoolean("discord_covers", false)
        set(value) = sp.edit().putBoolean("discord_covers", value).apply()

    /** Every song of the server is to be on this phone. */
    var keepAll: Boolean
        get() = sp.getBoolean("keep_all", false)
        set(value) = sp.edit().putBoolean("keep_all", value).apply()

    /** Songs that are fetched on this phone also go to the server. */
    var uploadNewSongs: Boolean
        get() = sp.getBoolean("upload_new_songs", true)
        set(value) = sp.edit().putBoolean("upload_new_songs", value).apply()

    /** What the app transfers by itself does not wait for Wi-Fi. */
    var syncOnMobileData: Boolean
        get() = sp.getBoolean("sync_on_mobile_data", false)
        set(value) = sp.edit().putBoolean("sync_on_mobile_data", value).apply()

    var autoUpdate: Boolean
        get() = sp.getBoolean("auto_update", true)
        set(value) = sp.edit().putBoolean("auto_update", value).apply()

    /** The version that Android did not install unseen. */
    var updateToConfirm: String?
        get() = sp.getString("update_to_confirm", null)
        set(value) = sp.edit().putString("update_to_confirm", value).apply()

    /** The version the user was asked about. */
    var offeredUpdate: String?
        get() = sp.getString("offered_update", null)
        set(value) = sp.edit().putString("offered_update", value).putLong("offered_update_at", System.currentTimeMillis()).apply()

    val offeredUpdateAt: Long
        get() = sp.getLong("offered_update_at", 0L)

    var localFolderUris: Set<String>
        get() = sp.getStringSet("local_folder_uris", emptySet())?.toSet() ?: emptySet()
        set(value) = sp.edit().putStringSet("local_folder_uris", value).apply()

    /** As of the last sync. */
    var readOnlyLibraries: Set<String>
        get() = sp.getStringSet("read_only_libraries", emptySet())?.toSet() ?: emptySet()
        set(value) = sp.edit().putStringSet("read_only_libraries", value).apply()

    /** "system", "dark" or "light". */
    var themeMode: String
        get() = sp.getString("theme_mode", null)?.takeIf { it == "dark" || it == "light" } ?: "system"
        set(value) = sp.edit().putString("theme_mode", value).apply()

    /** Names of the chosen sort orders by the key of their page. */
    var sortOrders: Map<String, String>
        get() = runCatching { Json.decodeFromString<Map<String, String>>(sp.getString("sort_orders", null) ?: "{}") }.getOrDefault(emptyMap())
        set(value) = sp.edit().putString("sort_orders", Json.encodeToString(value)).apply()

    /** [listener] is held weakly by Android, so the caller must keep a reference to it. */
    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        sp.registerOnSharedPreferenceChangeListener(listener)

    fun clearServerSession() {
        bearerToken = null
        sp.edit()
            .remove("username")
            .remove("user_role")
            .remove("keep_all")
            .apply()
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    private fun encryptToken(plain: String): String? = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val packed = ByteArray(1 + iv.size + ct.size)
        packed[0] = iv.size.toByte()
        System.arraycopy(iv, 0, packed, 1, iv.size)
        System.arraycopy(ct, 0, packed, 1 + iv.size, ct.size)
        Base64.encodeToString(packed, Base64.NO_WRAP)
    }.getOrNull()

    private fun decryptToken(encoded: String): String? = runCatching {
        val packed = Base64.decode(encoded, Base64.NO_WRAP)
        if (packed.size < 2) return null
        val ivLen = packed[0].toInt() and 0xFF
        if (packed.size <= 1 + ivLen) return null
        val iv = packed.copyOfRange(1, 1 + ivLen)
        val ct = packed.copyOfRange(1 + ivLen, packed.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(ct), Charsets.UTF_8)
    }.getOrNull()

    companion object {
        const val KEY_EVEN_VOLUME = "even_volume"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "onritsu_bearer_token_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
