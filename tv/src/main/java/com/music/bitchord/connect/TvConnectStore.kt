package com.music.bitchord.connect

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.music.bitchord.auth.EncryptedPrefs
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/** A phone this TV paired with, its shared key, and where it was last reached. */
@Serializable
internal data class TvPairedPhone(
    val id: String,
    val name: String,
    val platform: String,
    val form: String,
    /** Base64 of [ConnectCrypto.pairingKey]. */
    val key: String,
    val pairedAt: Long,
    /** Where it was last reached: tried first, never relied on. */
    val host: String? = null,
    val port: Int? = null,
) {
    fun toPairedDevice(): PairedDevice = PairedDevice(
        id = id,
        name = name,
        platform = platform,
        form = form,
        key = key,
        pairedAt = pairedAt,
    )
}

/**
 * Who this TV is to paired phones, and whom it trusts.
 *
 * Mirrors `manager.ts`'s `bitchord-connect.json` storage, backed by
 * [EncryptedPrefs.openSecure] so pairing keys are never written in plaintext.
 * Uses [java.util.Base64] so pure JVM unit tests can exercise key encoding
 * without Android stubs.
 */
internal class TvConnectStore private constructor(
    private val plain: SharedPreferences,
    private val secure: SharedPreferences,
) {
    val deviceId: String =
        plain.getString(KEY_ID, null)
            ?: ConnectCrypto.randomId().also { plain.edit().putString(KEY_ID, it).apply() }

    var enabled: Boolean
        get() = plain.getBoolean(KEY_ENABLED, true)
        set(value) = plain.edit().putBoolean(KEY_ENABLED, value).apply()

    /** The listener's own choice of name; null for the system's. */
    var customName: String?
        get() = plain.getString(KEY_NAME, null)?.takeIf { it.isNotBlank() }
        set(value) = plain.edit()
            .putString(KEY_NAME, value?.trim()?.take(60)?.takeIf { it.isNotEmpty() })
            .apply()

    fun paired(): List<TvPairedPhone> =
        secure.getString(KEY_PAIRED, null)
            ?.let {
                runCatching {
                    ConnectProtocol.json.decodeFromString(
                        ListSerializer(TvPairedPhone.serializer()),
                        it,
                    )
                }.getOrNull()
            }
            .orEmpty()

    fun find(id: String): TvPairedPhone? = paired().firstOrNull { it.id == id }

    fun keyOf(id: String): ByteArray? =
        find(id)?.let { runCatching { Base64.getDecoder().decode(it.key) }.getOrNull() }

    fun remember(phone: TvPairedPhone) {
        save(paired().filterNot { it.id == phone.id } + phone)
    }

    fun updateEndpoint(id: String, host: String, port: Int, name: String) {
        val current = paired()
        val existing = current.firstOrNull { it.id == id } ?: return
        if (existing.host == host && existing.port == port && existing.name == name) return
        save(current.map { if (it.id == id) it.copy(host = host, port = port, name = name) else it })
    }

    fun rename(id: String, name: String) {
        save(paired().map { if (it.id == id) it.copy(name = name) else it })
    }

    fun forget(id: String) {
        save(paired().filterNot { it.id == id })
    }

    private fun save(list: List<TvPairedPhone>) {
        secure.edit()
            .putString(
                KEY_PAIRED,
                ConnectProtocol.json.encodeToString(ListSerializer(TvPairedPhone.serializer()), list),
            )
            .commit()
    }

    companion object {
        private const val PLAIN = "bitchord_connect_tv"
        private const val SECURE = "bitchord_connect_tv_secure"
        private const val KEY_ID = "device_id"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_NAME = "name"
        private const val KEY_PAIRED = "paired"

        /** Null when the encrypted store cannot be opened: Connect stays off. */
        fun open(context: Context): TvConnectStore? {
            val secure = EncryptedPrefs.openSecure(context, SECURE) ?: return null
            return TvConnectStore(context.getSharedPreferences(PLAIN, Context.MODE_PRIVATE), secure)
        }

        fun defaultName(context: Context): String =
            ConnectStore.systemName(context).ifBlank {
                Build.MODEL.orEmpty().ifBlank { "Android TV" }
            }
    }
}
