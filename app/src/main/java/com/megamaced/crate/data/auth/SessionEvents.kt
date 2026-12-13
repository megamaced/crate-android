package com.megamaced.crate.data.auth

import com.megamaced.crate.data.api.FilesAppProblem
import com.megamaced.crate.util.UiText
import kotlinx.coroutines.flow.StateFlow

/**
 * The session as one request found it when it started: the signed-in account
 * (null when signed out), the session's epoch, and the revision of its Files
 * app grant. Taken once per request and carried as the request's tag, so its
 * credentials, the Files app account it goes through and any report about it
 * all belong to the same moment.
 */
data class SessionSnapshot(
    val account: StoredAccount?,
    val epoch: Int,
    val grant: Int,
) {
    companion object {
        /**
         * For a request made for [account] before it is signed in. No session
         * ever has its epoch, so nothing such a request reports can count.
         */
        fun beforeSignIn(account: StoredAccount) = SessionSnapshot(account, epoch = -1, grant = -1)
    }
}

/**
 * The session as the HTTP layer sees it: the snapshot each request takes, and
 * what requests learn about the session they were made for. [SessionManager]
 * in the app.
 *
 * Each report carries the snapshot its request was made with, and is ignored
 * once that session has ended or its Files app grant has been replaced: a late
 * answer says nothing about the session as it is now.
 */
interface SessionSignals {
    fun snapshot(): SessionSnapshot

    /** The server refused the session's credentials. */
    fun onUnauthorised(session: SessionSnapshot)

    /** The Nextcloud Files app couldn't carry one of the session's requests. */
    fun onFilesAppProblem(
        session: SessionSnapshot,
        problem: FilesAppProblem,
    )
}

/** What the sign-in screen needs from the session. [SessionManager] in the app. */
interface LoginSession {
    /**
     * Why the last session ended without the user signing out, for the
     * sign-in screen to explain; null when there is nothing to explain.
     */
    val signOutReason: StateFlow<UiText?>

    fun clearSignOutReason()

    /** See [SessionManager.onLoginSuccess]. */
    suspend fun onLoginSuccess(
        host: String,
        loginName: String,
        appPassword: String,
    ): Boolean

    /** See [SessionManager.onFilesAppLoginSuccess]. */
    suspend fun onFilesAppLoginSuccess(account: StoredAccount.FilesApp): Boolean

    /** See [SessionManager.onFilesAppLoginRefused]. */
    suspend fun onFilesAppLoginRefused(account: StoredAccount.FilesApp)
}
