package xyz.botolog.ghostify.mstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MStreamCredentialStoreTest {

    @Test
    fun startsEmptyAndStoresCredential() {
        val store = InMemoryMStreamCredentialStore()

        assertFalse(store.hasCredential())
        assertNull(store.readCredential())

        store.writeCredential("s3cret")
        assertTrue(store.hasCredential())
        assertEquals("s3cret", store.readCredential())
    }

    @Test
    fun blankWriteClearsStoredCredential() {
        val store = InMemoryMStreamCredentialStore("old")

        store.writeCredential("   ")

        assertFalse(store.hasCredential())
        assertNull(store.readCredential())
    }

    @Test
    fun clearRemovesStoredCredential() {
        val store = InMemoryMStreamCredentialStore("old")

        store.clear()

        assertFalse(store.hasCredential())
        assertNull(store.readCredential())
    }
}
