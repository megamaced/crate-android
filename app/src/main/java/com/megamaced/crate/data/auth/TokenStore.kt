package com.megamaced.crate.data.auth

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import dagger.hilt.android.qualifiers.ApplicationContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import javax.inject.Inject
import javax.inject.Singleton

/** The account a session is signed in with. */
sealed interface StoredAccount {
    /**
     * The server's base URL, including any subdirectory it is served from,
     * without a trailing slash.
     */
    val host: String

    /** Signed in with Login Flow v2: this app holds an app password for the account. */
    data class AppPassword(
        override val host: String,
        val loginName: String,
        val appPassword: String,
    ) : StoredAccount

    /**
     * Signed in through the Nextcloud Files app, which carries every request
     * for the account and holds its credentials. This app holds none.
     */
    data class FilesApp(
        override val host: String,
        /** The account's name in the Files app, which requests are carried for. */
        val accountName: String,
        /** The canonical Nextcloud user id. */
        val userId: String,
        /**
         * The Android account type, which says which Files app (stable,
         * beta, QA) holds the account: they can hold accounts of the same
         * name.
         */
        val accountType: String,
    ) : StoredAccount
}

/**
 * [host] as a session stores it: any base path (subdirectory installs) kept,
 * but without the trailing slash HttpUrl always renders, so HostInterceptor
 * can concatenate. Null when it isn't a usable absolute URL.
 */
internal fun baseUrl(host: String): String? = host.toHttpUrlOrNull()?.toString()?.trimEnd('/')

@Singleton
class TokenStore internal constructor(
    openPrefs: () -> SharedPreferences,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : this({
        val masterKey = MasterKey
            .Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        EncryptedSharedPreferences.create(
            context,
            PREFS_FILE,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    })

    private val prefs: SharedPreferences by lazy(openPrefs)

    /**
     * The signed-in account, or null when signed out. A store with no
     * [KEY_KIND] was written before Files-app accounts existed and holds an
     * app password.
     */
    fun getAccount(): StoredAccount? {
        val host = prefs.getString(KEY_HOST, null) ?: return null
        return when (prefs.getString(KEY_KIND, KIND_APP_PASSWORD)) {
            KIND_APP_PASSWORD -> {
                val loginName = prefs.getString(KEY_LOGIN_NAME, null) ?: return null
                val appPassword = prefs.getString(KEY_APP_PASSWORD, null) ?: return null
                StoredAccount.AppPassword(host, loginName, appPassword)
            }

            KIND_FILES_APP -> {
                val accountName = prefs.getString(KEY_FILES_ACCOUNT_NAME, null) ?: return null
                val userId = prefs.getString(KEY_USER_ID, null) ?: return null
                val accountType = prefs.getString(KEY_FILES_ACCOUNT_TYPE, null) ?: return null
                StoredAccount.FilesApp(host, accountName, userId, accountType)
            }

            else -> {
                null
            }
        }
    }

    /** Replaces whatever is stored with [account]. */
    fun save(account: StoredAccount) {
        val editor = prefs
            .edit()
            .clear()
            .putString(KEY_HOST, account.host)
        when (account) {
            is StoredAccount.AppPassword -> {
                editor
                    .putString(KEY_KIND, KIND_APP_PASSWORD)
                    .putString(KEY_LOGIN_NAME, account.loginName)
                    .putString(KEY_APP_PASSWORD, account.appPassword)
            }

            is StoredAccount.FilesApp -> {
                editor
                    .putString(KEY_KIND, KIND_FILES_APP)
                    .putString(KEY_FILES_ACCOUNT_NAME, account.accountName)
                    .putString(KEY_USER_ID, account.userId)
                    .putString(KEY_FILES_ACCOUNT_TYPE, account.accountType)
            }
        }
        editor.apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val PREFS_FILE = "crate_auth"
        private const val KEY_KIND = "kind"
        private const val KEY_HOST = "host"
        private const val KEY_LOGIN_NAME = "login_name"
        private const val KEY_APP_PASSWORD = "app_password"
        private const val KEY_FILES_ACCOUNT_NAME = "files_account_name"
        private const val KEY_USER_ID = "user_id"
        private const val KEY_FILES_ACCOUNT_TYPE = "files_account_type"
        private const val KIND_APP_PASSWORD = "app_password"
        private const val KIND_FILES_APP = "files_app"
    }
}
