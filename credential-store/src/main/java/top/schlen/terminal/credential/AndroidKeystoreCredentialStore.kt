// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.credential

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class AndroidKeystoreCredentialStore(context: Context) : CredentialStore {
    private val appContext = context.applicationContext
    private val dir = File(appContext.filesDir, "credentials").apply { mkdirs() }
    private val metadataFile = File(dir, "metadata.json")
    private val metadata = linkedMapOf<String, StoredCredential>()

    init {
        loadMetadata()
    }

    @Synchronized
    override fun storeOnce(label: String, kind: String, plaintext: ByteArray): StoredCredential {
        val key = ensureKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        val id = "cred-${System.currentTimeMillis()}-${(1000..9999).random()}"
        val payload = byteArrayOf(FORMAT_VERSION, iv.size.toByte()) + iv + ciphertext
        val file = File(dir, "$id.bin")
        file.writeBytes(payload)
        file.setReadable(true, true)
        file.setWritable(true, true)
        val hint = maskHint(plaintext)
        val record = StoredCredential(
            refId = id,
            label = label,
            kind = kind,
            maskedHint = hint,
            keystoreAliasRef = KEY_ALIAS,
            createdAt = System.currentTimeMillis(),
        )
        metadata[id] = record
        saveMetadata()
        plaintext.fill(0)
        return record
    }

    @Synchronized
    override fun readOnce(refId: String): ByteArray? {
        val file = File(dir, "$refId.bin")
        if (!file.isFile) return null
        return runCatching {
            val payload = file.readBytes()
            if (payload.size < 3 || payload[0] != FORMAT_VERSION) return null
            val ivSize = payload[1].toInt() and 0xff
            if (payload.size < 2 + ivSize) return null
            val iv = payload.copyOfRange(2, 2 + ivSize)
            val ciphertext = payload.copyOfRange(2 + ivSize, payload.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, ensureKey(), GCMParameterSpec(128, iv))
            cipher.doFinal(ciphertext)
        }.getOrNull()
    }

    @Synchronized
    override fun delete(refId: String): Boolean {
        val removed = File(dir, "$refId.bin").delete()
        metadata.remove(refId)
        saveMetadata()
        return removed
    }

    @Synchronized
    fun list(): List<StoredCredential> = metadata.values.toList()

    private fun ensureKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun maskHint(plaintext: ByteArray): String {
        if (plaintext.isEmpty()) return ""
        val text = String(plaintext)
        return if (text.length <= 6) "****" else "****" + text.takeLast(4)
    }

    private fun loadMetadata() {
        if (!metadataFile.isFile) return
        runCatching {
            val array = JSONArray(metadataFile.readText())
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                val record = StoredCredential(
                    refId = o.getString("refId"),
                    label = o.optString("label"),
                    kind = o.optString("kind"),
                    maskedHint = o.optString("maskedHint"),
                    keystoreAliasRef = o.optString("keystoreAliasRef", KEY_ALIAS),
                    createdAt = o.optLong("createdAt"),
                )
                metadata[record.refId] = record
            }
        }
    }

    private fun saveMetadata() {
        runCatching {
            val array = JSONArray()
            metadata.values.forEach { record ->
                array.put(JSONObject().apply {
                    put("refId", record.refId)
                    put("label", record.label)
                    put("kind", record.kind)
                    put("maskedHint", record.maskedHint)
                    put("keystoreAliasRef", record.keystoreAliasRef)
                    put("createdAt", record.createdAt)
                })
            }
            val tmp = File(dir, "metadata.json.tmp")
            tmp.writeText(array.toString())
            if (!tmp.renameTo(metadataFile)) {
                tmp.copyTo(metadataFile, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "schlen_credentials_master_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val FORMAT_VERSION: Byte = 1
    }
}
