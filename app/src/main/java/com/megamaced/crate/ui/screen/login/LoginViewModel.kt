package com.megamaced.crate.ui.screen.login

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.megamaced.crate.R
import com.megamaced.crate.data.auth.LoginFlowException
import com.megamaced.crate.data.auth.LoginFlowInitResponse
import com.megamaced.crate.data.auth.LoginFlowStatus
import com.megamaced.crate.data.auth.LoginSession
import com.megamaced.crate.data.auth.NextcloudLoginFlow
import com.megamaced.crate.data.auth.StoredAccount
import com.megamaced.crate.util.UiText
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class LoginUiState(
    val hostInput: String = "",
    val isLoading: Boolean = false,
    val error: UiText? = null,
    val loginUrl: String? = null,
    val isPolling: Boolean = false,
    /** Checking an account picked from the Nextcloud Files app. */
    val isCheckingFilesAccount: Boolean = false,
    val loginSuccess: Boolean = false,
    /**
     * Why the server refused a sign-in that the browser half completed, or
     * why the last session ended without the user signing out. It stays on
     * screen until the next attempt, unlike [error]: the user reads it on
     * returning from the browser, which may still say the account is
     * connected.
     */
    val refusal: UiText? = null,
) {
    val isBusy: Boolean get() = isLoading || isPolling || isCheckingFilesAccount
}

@HiltViewModel
class LoginViewModel
    @Inject
    constructor(
        private val loginFlow: NextcloudLoginFlow,
        private val session: LoginSession,
    ) : ViewModel() {
        private val _uiState = MutableStateFlow(LoginUiState(refusal = session.signOutReason.value))
        val uiState: StateFlow<LoginUiState> = _uiState.asStateFlow()

        init {
            // Shown once, by this screen.
            session.clearSignOutReason()
        }

        /**
         * The in-flight login attempt. Tracked so a fresh attempt cancels the
         * previous long-poll instead of leaving it running — two concurrent
         * flows would each be able to mint an app password.
         */
        private var flowJob: Job? = null

        fun onHostChanged(host: String) {
            _uiState.update { it.copy(hostInput = host, error = null, refusal = null) }
        }

        fun startLogin() {
            // The Go key on the keyboard is not gated on isLoading/isPolling
            // the way the button is, so guard the entry point itself.
            if (_uiState.value.isBusy) return
            val host = _uiState.value.hostInput.trim()
            if (host.isBlank()) {
                _uiState.update { it.copy(error = UiText.Res(R.string.login_error_enter_url)) }
                return
            }

            // Force HTTPS: the Login Flow v2 exchange carries the app password,
            // so never let a user-typed http:// scheme send it in cleartext.
            val normalisedHost =
                when {
                    host.startsWith("https://") -> host
                    host.startsWith("http://") -> "https://" + host.removePrefix("http://")
                    else -> "https://$host"
                }

            _uiState.update { it.copy(isLoading = true, error = null, refusal = null) }

            flowJob?.cancel()
            flowJob = viewModelScope.launch {
                val result = withContext(Dispatchers.IO) {
                    loginFlow.initiate(normalisedHost)
                }
                result.fold(
                    onSuccess = { initResponse -> onFlowInitiated(initResponse, normalisedHost) },
                    onFailure = { e ->
                        val reason = (e as? LoginFlowException)?.reason
                            ?: UiText.Res(R.string.login_error_connection_failed)
                        _uiState.update { it.copy(isLoading = false, error = reason) }
                    },
                )
            }
        }

        private fun onFlowInitiated(
            initResponse: LoginFlowInitResponse,
            normalisedHost: String,
        ) {
            _uiState.update {
                it.copy(
                    isLoading = false,
                    loginUrl = initResponse.login,
                    isPolling = true,
                )
            }

            flowJob = viewModelScope.launch {
                val status = withContext(Dispatchers.IO) {
                    loginFlow.poll(
                        endpoint = initResponse.poll.endpoint,
                        token = initResponse.poll.token,
                        expectedOrigin = normalisedHost,
                    )
                }
                when (status) {
                    is LoginFlowStatus.Success -> {
                        val refusal = loginFlow.refusalFor(status.result)
                        if (refusal != null) {
                            _uiState.update { it.copy(isPolling = false, refusal = refusal) }
                            return@launch
                        }
                        val stored = session.onLoginSuccess(
                            host = status.result.server,
                            loginName = status.result.loginName,
                            appPassword = status.result.appPassword,
                        )
                        if (stored) {
                            _uiState.update { it.copy(isPolling = false, loginSuccess = true) }
                        } else {
                            _uiState.update {
                                it.copy(
                                    isPolling = false,
                                    error = UiText.Res(R.string.login_error_unusable_address),
                                )
                            }
                        }
                    }

                    is LoginFlowStatus.Error -> {
                        _uiState.update {
                            it.copy(isPolling = false, error = status.reason)
                        }
                    }
                }
            }
        }

        /**
         * Signs in with [account], picked from the Nextcloud Files app; null
         * when the picker was cancelled or failed, which the picker has
         * explained itself.
         */
        fun signInWithFilesApp(account: StoredAccount.FilesApp?) {
            if (account == null || _uiState.value.isBusy) return
            _uiState.update { it.copy(isCheckingFilesAccount = true, error = null, refusal = null) }
            flowJob?.cancel()
            flowJob = viewModelScope.launch {
                val refusal = loginFlow.refusalFor(account)
                if (refusal != null) {
                    session.onFilesAppLoginRefused(account)
                    _uiState.update { it.copy(isCheckingFilesAccount = false, refusal = refusal) }
                    return@launch
                }
                val stored = session.onFilesAppLoginSuccess(account)
                _uiState.update {
                    if (stored) {
                        it.copy(isCheckingFilesAccount = false, loginSuccess = true)
                    } else {
                        // Most likely its grant was lost on the way; picking it again asks for a new one.
                        it.copy(isCheckingFilesAccount = false, error = UiText.Res(R.string.login_error_files_access_refused))
                    }
                }
            }
        }

        fun dismissError() {
            _uiState.update { it.copy(error = null) }
        }
    }
