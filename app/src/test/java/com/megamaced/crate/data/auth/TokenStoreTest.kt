package com.megamaced.crate.data.auth

import com.megamaced.crate.testing.InMemorySharedPreferences
import com.megamaced.crate.testing.filesAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class TokenStoreTest {
    private val prefs = InMemorySharedPreferences()
    private val store = TokenStore { prefs }

    private val appPassword = StoredAccount.AppPassword("https://cloud.example.com", "alice@example.com", "app-pass")
    private val filesApp = filesAccount()

    @Test
    fun `an install from before Files-app accounts reads as its app password`() {
        // What every earlier version wrote: no account kind.
        prefs.values += mapOf("host" to appPassword.host, "login_name" to appPassword.loginName, "app_password" to "app-pass")

        assertEquals(appPassword, store.getAccount())
    }

    @Test
    fun `both kinds of account read back as they were saved`() {
        store.save(appPassword)
        assertEquals(appPassword, store.getAccount())

        store.save(filesApp)
        assertEquals(filesApp, store.getAccount())
    }

    @Test
    fun `saving one kind of account leaves nothing of the other behind`() {
        store.save(appPassword)
        store.save(filesApp)
        assertFalse("login_name" in prefs.values)
        assertFalse("app_password" in prefs.values)

        store.save(appPassword)
        assertFalse("files_account_name" in prefs.values)
        assertFalse("user_id" in prefs.values)
        assertFalse("files_account_type" in prefs.values)
    }

    @Test
    fun `an incomplete or unknown account reads as signed out`() {
        assertNull(store.getAccount())

        prefs.values += mapOf("host" to filesApp.host, "kind" to "files_app", "files_account_name" to "alice@cloud")
        assertNull(store.getAccount())

        // Without the Files app it is in.
        prefs.values += mapOf("user_id" to "alice")
        assertNull(store.getAccount())

        prefs.values += mapOf("files_account_type" to "nextcloud", "kind" to "something_else")
        assertNull(store.getAccount())

        store.save(filesApp)
        store.clear()
        assertNull(store.getAccount())
    }
}
