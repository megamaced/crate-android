package com.megamaced.crate.data.auth

import com.megamaced.crate.R
import com.megamaced.crate.data.api.FilesAppProblem
import com.megamaced.crate.util.UiText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A session that a report ended: the epoch its end started, and why. */
internal data class SessionEnd(
    val epoch: Int,
    val reason: UiText?,
)

/**
 * The session as requests see it, and what their reports do to it, apart from
 * the Android pieces that carry the consequences out ([SessionManager]).
 *
 * Every read ([snapshot]) and every change happens under one lock. A request's
 * snapshot is one consistent moment, and a report is checked against the
 * session as it is now and acted on in the same step, so one from an earlier
 * session or an earlier Files app grant changes nothing. Every change to the
 * epoch or the grant revision also cancels the calls made before it
 * ([cancelCalls]): they carry credentials or a grant that no longer apply.
 */
internal class SessionState(
    private val tokenStore: TokenStore,
    private val cancelCalls: () -> Unit,
) {
    private val lock = Any()

    // Serialises what follows each sign-in and sign-out; see afterTransition.
    private val effects = Any()

    // Moves on whenever the Files app grant may have changed: at sign-in, and
    // when the Files app grants access again.
    private var grant = 0

    private val _filesAppAccessRevoked = MutableStateFlow(false)
    val filesAppAccessRevoked: StateFlow<Boolean> = _filesAppAccessRevoked.asStateFlow()

    fun snapshot(): SessionSnapshot =
        synchronized(lock) {
            SessionSnapshot(tokenStore.getAccount(), SessionGeneration.current(), grant)
        }

    /** Starts a sign-in's epoch: the claim step of [AccountSequence.signIn]. */
    fun claim(): Int =
        synchronized(lock) {
            cancelCalls()
            SessionGeneration.advance()
        }

    /**
     * Makes [account] the session's and [publish]es it: the store step of a
     * sign-in (see [AccountSequence.signIn]). It runs one at a time with what
     * follows a sign-out ([afterTransition]), so the two never interleave.
     * False, storing nothing, when [granted] finds the Files app grant the
     * account was picked with gone: the library stores it before the sign-in
     * starts, where a sign-out's clean-up already under way can drop it.
     */
    fun start(
        account: StoredAccount,
        granted: () -> Boolean,
        publish: () -> Unit,
    ): Boolean =
        synchronized(effects) {
            if (!granted()) return false
            synchronized(lock) {
                cancelCalls()
                tokenStore.save(account)
                grant++
                _filesAppAccessRevoked.value = false
            }
            publish()
            true
        }

    /** Takes back a [start] that a sign-out overtook, with the requests made in it. */
    fun discard() =
        synchronized(lock) {
            cancelCalls()
            tokenStore.clear()
            grant++
        }

    /**
     * Ends the session; returns the epoch its end started, or null when there
     * is no session to end. A session ends once, so what follows its end
     * runs once.
     */
    fun end(): Int? =
        synchronized(lock) {
            tokenStore.getAccount() ?: return null
            cancelCalls()
            val epoch = SessionGeneration.advance()
            tokenStore.clear()
            _filesAppAccessRevoked.value = false
            epoch
        }

    /**
     * The server refused [session]'s credentials: the end of it, if it is
     * still the current session and grant. A Files-app session's credentials
     * are the Files app's, so that is where the user has to fix them.
     */
    fun onUnauthorised(session: SessionSnapshot): SessionEnd? =
        synchronized(lock) {
            if (!isCurrent(session)) return null
            val reason =
                if (session.account is StoredAccount.FilesApp) UiText.Res(R.string.session_error_files_app_unauthorised) else null
            SessionEnd(end() ?: return null, reason)
        }

    /**
     * What the Files app failing to carry a request does to [session], if it
     * is still the current session and grant. Without the Files app or the
     * account in it the session is over. A refused grant can be given again
     * without losing anything, so the session stays and
     * [filesAppAccessRevoked] asks for it. Anything else is for the request's
     * own caller to report.
     */
    fun onFilesAppProblem(
        session: SessionSnapshot,
        problem: FilesAppProblem,
    ): SessionEnd? =
        synchronized(lock) {
            if (!isCurrent(session)) return null
            when (problem) {
                FilesAppProblem.NotInstalled -> {
                    SessionEnd(end() ?: return null, UiText.Res(R.string.session_error_files_app_missing))
                }

                FilesAppProblem.AccountMissing -> {
                    SessionEnd(end() ?: return null, UiText.Res(R.string.session_error_files_account_missing))
                }

                FilesAppProblem.AccessRevoked -> {
                    _filesAppAccessRevoked.value = true
                    null
                }

                FilesAppProblem.NotResponding, FilesAppProblem.Outdated -> {
                    null
                }
            }
        }

    /**
     * The Files app granted access to [account] again. Only the signed-in
     * account is taken: the same server, user and Files app. Anything else
     * would be a new sign-in, so it changes nothing and returns false, and
     * the grant the picker stored for it is never used (the Files app client
     * checks every grant against the session's account).
     */
    fun onFilesAppAccessGranted(account: StoredAccount.FilesApp): Boolean =
        synchronized(lock) {
            val current = tokenStore.getAccount() as? StoredAccount.FilesApp ?: return false
            if (baseUrl(account.host) != current.host ||
                account.userId != current.userId ||
                account.accountType != current.accountType
            ) {
                return false
            }
            cancelCalls()
            // The library keeps the new token under the account's name, which
            // is normally unchanged.
            if (account.accountName != current.accountName) {
                tokenStore.save(current.copy(accountName = account.accountName))
            }
            grant++
            _filesAppAccessRevoked.value = false
            true
        }

    /**
     * Runs [block], what follows the sign-in, sign-out or new grant made in
     * [epoch] (dropping the Files app grant, publishing the state, starting or
     * stopping sync), unless a sign-in or sign-out has started since. Those
     * run one at a time, and so does a sign-in's [start], so the latest
     * one's are always the last to run: a sign-out's that lag behind can't
     * undo the sign-in after it.
     */
    fun afterTransition(
        epoch: Int,
        block: () -> Unit,
    ) {
        synchronized(effects) {
            if (epoch == SessionGeneration.current()) block()
        }
    }

    /**
     * Runs [block], the clean-up after a sign-in with [account] was refused,
     * unless the session is signed in under the same Files app account name:
     * the library keeps grants by name alone, so the grant there may be the
     * session's. One at a time with a sign-in's [start], so a sign-in can't
     * check its grant before the clean-up and store its account after.
     */
    fun afterRefusal(
        account: StoredAccount.FilesApp,
        block: () -> Unit,
    ) {
        synchronized(effects) {
            val current = synchronized(lock) { tokenStore.getAccount() } as? StoredAccount.FilesApp
            if (current?.accountName != account.accountName) block()
        }
    }

    /** Puts the request for access away until a request is refused again. */
    fun dismissFilesAppAccessPrompt() {
        _filesAppAccessRevoked.value = false
    }

    private fun isCurrent(session: SessionSnapshot): Boolean = session.epoch == SessionGeneration.current() && session.grant == grant
}
