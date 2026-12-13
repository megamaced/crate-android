package com.megamaced.crate.data.auth

import android.content.Context
import coil3.SingletonImageLoader
import com.megamaced.crate.data.api.FilesAppClient
import com.megamaced.crate.data.api.FilesAppProblem
import com.megamaced.crate.data.db.CrateDatabase
import com.megamaced.crate.data.prefs.UserPreferences
import com.megamaced.crate.sync.SyncScheduler
import com.megamaced.crate.util.UiText
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Dispatcher
import javax.inject.Inject
import javax.inject.Singleton

sealed interface AuthState {
    data object Unknown : AuthState

    data object Authenticated : AuthState

    data object Unauthenticated : AuthState
}

@Singleton
class SessionManager
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val tokenStore: TokenStore,
        private val userPreferences: UserPreferences,
        private val database: CrateDatabase,
        private val syncScheduler: SyncScheduler,
        private val filesAppClient: FilesAppClient,
        calls: Dispatcher,
    ) : SessionSignals,
        LoginSession {
        private val _authState = MutableStateFlow<AuthState>(AuthState.Unknown)
        val authState: StateFlow<AuthState> = _authState.asStateFlow()

        private val _signOutReason = MutableStateFlow<UiText?>(null)
        override val signOutReason: StateFlow<UiText?> = _signOutReason.asStateFlow()

        // The account, epoch and Files app grant requests see, and what their
        // reports do to them. Every change cancels the app's calls in flight.
        private val state = SessionState(tokenStore, cancelCalls = calls::cancelAll)

        /**
         * True while the Nextcloud Files app refuses this Files-app session's
         * grant. Granting access again ([onFilesAppAccessGranted]) restores
         * the session as it was, local data included.
         */
        val filesAppAccessRevoked: StateFlow<Boolean> = state.filesAppAccessRevoked

        // Application-scoped — SessionManager is @Singleton so this lives
        // for the process lifetime. Used to fire-and-forget the DataStore
        // wipe on logout from synchronous callers (AuthInterceptor).
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        // The order every account switch runs in; see AccountSequence.
        private val sequence = AccountSequence(wipe = ::wipeAccountData)

        /**
         * The session as a request starting now sees it. Its epoch is the
         * session generation, bumped on every sign-in and sign-out (see
         * [SessionGeneration]).
         *
         * The clean-up on logout is asynchronous and a request in flight when
         * it happens can answer 401 long afterwards, so both need a way to ask
         * "is the session I belong to still the current one?". Without it a
         * stale 401 signs out — and wipes the database of — whoever is signed
         * in by the time it lands; and a stale success writes the previous
         * account's data into the next one's cache.
         */
        override fun snapshot(): SessionSnapshot = state.snapshot()

        init {
            refreshState()
        }

        fun refreshState() {
            _authState.value = if (tokenStore.getAccount() != null) {
                AuthState.Authenticated
            } else {
                AuthState.Unauthenticated
            }
        }

        /**
         * Ends the session. [reason] is why, when the user didn't ask for it:
         * the sign-in screen explains it.
         */
        fun logout(reason: UiText? = null) {
            state.end()?.let { ended(SessionEnd(it, reason)) }
        }

        /** Carries out what follows a session's [end], unless a newer sign-in or sign-out has taken over. */
        private fun ended(end: SessionEnd) {
            state.afterTransition(end.epoch) {
                // A Files-app session leaves nothing on the server to revoke:
                // the grant is the Files app's. Only the token it gave this
                // app goes.
                filesAppClient.forget()
                _signOutReason.value = end.reason
                // Stop the background sync too. Without this the periodic and
                // foreground workers keep firing against an unresolvable
                // placeholder host and burn exponential-backoff retries forever.
                syncScheduler.cancelSync()
                // Last: it opens the sign-in screen, once nothing is left to clean up.
                _authState.value = AuthState.Unauthenticated
            }
            scope.launch { sequence.forget(end.epoch) }
        }

        /**
         * Erases everything the signed-out account left on the device. Run by
         * [sequence] under its lock, exclusive with session-bound cache writes,
         * and only while the switch that asked for it is still the latest:
         * every step here destroys data, and after a newer sign-in that data
         * belongs to whoever is signed in now. Sign-in runs it too, so losing
         * the race on logout costs nothing.
         */
        private suspend fun wipeAccountData() {
            // Forgets the sync cursor and wipe marker, and the server profile
            // mirrored locally (hidden categories, the online-recommendations
            // opt-in, the last category) — all of it belongs to the account
            // being left behind.
            userPreferences.clearAccountScoped()
            // Drop all cached collection data: delta sync only wipes the local
            // DB when the server reports a newer wipedAt, so without this a
            // login as a different (never-wiped) account would merge the
            // previous user's rows into the new one's collection.
            database.clearAllTables()
            // Coil caches are keyed by item id with no user/host scope, so evict
            // them too — otherwise account B could be served account A's
            // artwork/photos for a colliding id.
            val loader = SingletonImageLoader.get(context)
            loader.memoryCache?.clear()
            loader.diskCache?.clear()
        }

        /**
         * Clears what the previous account left, then persists the credentials
         * the login flow returned and reports the session ready. Returns false
         * — leaving the session unauthenticated — when [host] is not a usable
         * absolute URL, rather than storing a host every later request would
         * silently fail to reach, or when a sign-out or another sign-in took
         * over while the wipe ran (see [AccountSequence.signIn]).
         */
        override suspend fun onLoginSuccess(
            host: String,
            loginName: String,
            appPassword: String,
        ): Boolean {
            val base = baseUrl(host) ?: return false
            if (loginName.isBlank() || appPassword.isBlank()) return false
            return startSession(StoredAccount.AppPassword(base, loginName, appPassword))
        }

        /**
         * [onLoginSuccess] for an account picked from the Nextcloud Files app,
         * which then carries the session's requests. False too when the grant
         * the account was picked with is gone by the time it is stored (see
         * [SessionState.start]); picking it again gives a new one.
         */
        override suspend fun onFilesAppLoginSuccess(account: StoredAccount.FilesApp): Boolean {
            val base = baseUrl(account.host) ?: return false
            if (account.accountName.isBlank() || account.userId.isBlank() || account.accountType.isBlank()) return false
            return startSession(account.copy(host = base))
        }

        /**
         * Forgets the token the Files app granted for [account], picked and
         * then refused at sign-in. There is nothing to revoke on the server,
         * since the grant is the Files app's. A token kept under the signed-in
         * session's account name stays (see [SessionState.afterRefusal]).
         */
        override suspend fun onFilesAppLoginRefused(account: StoredAccount.FilesApp) {
            withContext(Dispatchers.IO) {
                state.afterRefusal(account) { filesAppClient.forget(account) }
            }
        }

        private suspend fun startSession(account: StoredAccount): Boolean {
            var epoch = 0
            val signedIn =
                withContext(Dispatchers.IO) {
                    sequence.signIn(
                        claim = state::claim,
                        store = {
                            state.start(
                                account,
                                // The grant the account was picked with, still there.
                                granted = { account !is StoredAccount.FilesApp || filesAppClient.holdsGrantFor(account) },
                                publish = {
                                    epoch = SessionGeneration.current()
                                    _signOutReason.value = null
                                    _authState.value = AuthState.Authenticated
                                },
                            )
                        },
                        undo = {
                            state.discard()
                            _authState.value = AuthState.Unauthenticated
                        },
                    )
                }
            if (!signedIn) return false
            scope.launch {
                state.afterTransition(epoch) {
                    syncScheduler.ensurePeriodicSync()
                    syncScheduler.syncNow()
                }
            }
            return true
        }

        /**
         * Signs out in response to a 401, but only while [session], the one
         * the request was made in, is still the live session and grant. A
         * response that belongs to a session the user has already left says
         * nothing about the one they are in now.
         */
        override fun onUnauthorised(session: SessionSnapshot) {
            state.onUnauthorised(session)?.let(::ended)
        }

        /** Acts on a request the Nextcloud Files app couldn't carry; see [SessionState.onFilesAppProblem]. */
        override fun onFilesAppProblem(
            session: SessionSnapshot,
            problem: FilesAppProblem,
        ) {
            state.onFilesAppProblem(session, problem)?.let(::ended)
        }

        /**
         * The Files app granted access again, to [account]. False, changing
         * nothing, unless it is the signed-in account; see
         * [SessionState.onFilesAppAccessGranted].
         */
        fun onFilesAppAccessGranted(account: StoredAccount.FilesApp): Boolean {
            val epoch = SessionGeneration.current()
            if (!state.onFilesAppAccessGranted(account)) return false
            state.afterTransition(epoch) { syncScheduler.syncNow() }
            return true
        }

        /** Puts the request for access away until a request is refused again. */
        fun dismissFilesAppAccessPrompt() {
            state.dismissFilesAppAccessPrompt()
        }

        override fun clearSignOutReason() {
            _signOutReason.value = null
        }
    }
