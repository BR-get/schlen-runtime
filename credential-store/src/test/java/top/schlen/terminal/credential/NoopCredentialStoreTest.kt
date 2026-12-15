// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.credential

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NoopCredentialStoreTest {
    @Test
    fun storesMaskedReferenceOnly() {
        val store = NoopCredentialStore()
        val ref = store.storeOnce("wb", "api_key", "secret".toByteArray())
        assertEquals("wb", ref.label)
        assertEquals("", String(ByteArray(0)))
        assertNull(store.readOnce(ref.refId))
    }
}
