// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.credential

import java.io.InputStream

data class StoredCredential(
    val refId: String,
    val label: String,
    val kind: String,
    val maskedHint: String,
    val keystoreAliasRef: String,
    val createdAt: Long,
)

interface CredentialStore {
    fun storeOnce(label: String, kind: String, plaintext: ByteArray): StoredCredential
    fun readOnce(refId: String): ByteArray?
    fun delete(refId: String): Boolean
}

class NoopCredentialStore : CredentialStore {
    override fun storeOnce(label: String, kind: String, plaintext: ByteArray): StoredCredential {
        val hint = if (plaintext.isEmpty()) "" else "*" + plaintext.last().toInt().toString().takeLast(1)
        plaintext.fill(0)
        return StoredCredential(
            refId = "stub-${System.currentTimeMillis()}",
            label = label,
            kind = kind,
            maskedHint = hint,
            keystoreAliasRef = "stub-alias",
            createdAt = System.currentTimeMillis(),
        )
    }

    override fun readOnce(refId: String): ByteArray? = null
    override fun delete(refId: String): Boolean = true
}
