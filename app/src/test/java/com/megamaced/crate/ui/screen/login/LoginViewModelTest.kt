package com.megamaced.crate.ui.screen.login

import com.megamaced.crate.R
import com.megamaced.crate.data.api.FilesAppException
import com.megamaced.crate.data.api.FilesAppHttpException
import com.megamaced.crate.data.api.FilesAppProblem
import com.megamaced.crate.data.auth.LoginSession
import com.megamaced.crate.data.auth.NextcloudLoginFlow
import com.megamaced.crate.data.auth.StoredAccount
import com.megamaced.crate.testing.FakeFilesAppClient
import com.megamaced.crate.testing.filesAccount
import com.megamaced.crate.testing.filesAppAnswer
import com.megamaced.crate.util.UiText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Signing in with an account picked from the Nextcloud Files app. The Crate
 * check runs on OkHttp's threads with a real deadline, so the ViewModel runs
 * on a real thread and the test waits in real time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LoginViewModelTest {
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val files = FakeFilesAppClient()
    private val session = FakeLoginSession()

    private val account = filesAccount()

    @Before
    fun setUp() {
        Dispatchers.setMain(main)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        main.close()
    }

    private fun viewModel() = LoginViewModel(NextcloudLoginFlow(files), session)

    private fun LoginViewModel.settled(): LoginUiState =
        runBlocking {
            withTimeout(5_000) {
                uiState.first { !it.isBusy && (it.loginSuccess || it.refusal != null || it.error != null) }
            }
        }

    @Test
    fun `a Files account on a server with Crate signs in`() {
        files.answer = { filesAppAnswer("""{"ocs":{"meta":{"statuscode":200},"data":{"userId":"alice"}}}""") }
        val vm = viewModel()

        vm.signInWithFilesApp(account)

        assertTrue(vm.settled().loginSuccess)
        assertEquals(listOf(account), session.filesSignIns)
        assertEquals(
            "/ocs/v2.php/apps/crate/api/v1/me",
            files.requests
                .single()
                .second.path,
        )
        assertTrue(session.filesRefusals.isEmpty())
    }

    @Test
    fun `a Files account on a server without Crate is refused, and its token forgotten`() {
        files.answer = { throw FilesAppHttpException(404, NO_SUCH_ROUTE_BODY) }
        val vm = viewModel()

        vm.signInWithFilesApp(account)

        val state = vm.settled()
        assertEquals(UiText.Res(R.string.login_error_crate_missing), state.refusal)
        assertFalse(state.loginSuccess)
        assertTrue(session.filesSignIns.isEmpty())
        assertEquals(listOf(account), session.filesRefusals)
    }

    @Test
    fun `a Files account without HTTPS is refused before anything is sent`() {
        val vm = viewModel()

        val plain = account.copy(host = "http://cloud.example.com")
        vm.signInWithFilesApp(plain)

        assertEquals(UiText.Res(R.string.login_error_files_account_not_https), vm.settled().refusal)
        assertTrue(files.requests.isEmpty())
        assertTrue(session.filesSignIns.isEmpty())
        assertEquals(listOf(plain), session.filesRefusals)
    }

    @Test
    fun `a check the Files app can't answer doesn't block the sign-in`() {
        files.answer = { throw FilesAppException(FilesAppProblem.NotResponding) }
        val vm = viewModel()

        vm.signInWithFilesApp(account)

        assertTrue(vm.settled().loginSuccess)
        assertEquals(listOf(account), session.filesSignIns)
    }

    @Test
    fun `a Files sign-in that can't be stored asks for the account again`() {
        files.answer = { filesAppAnswer("""{"ocs":{"meta":{"statuscode":200},"data":{"userId":"alice"}}}""") }
        session.filesStored = false
        val vm = viewModel()

        vm.signInWithFilesApp(account)

        val state = vm.settled()
        assertFalse(state.loginSuccess)
        assertEquals(UiText.Res(R.string.login_error_files_access_refused), state.error)
    }

    @Test
    fun `a cancelled pick changes nothing`() {
        val vm = viewModel()

        vm.signInWithFilesApp(null)

        assertEquals(LoginUiState(), vm.uiState.value)
        assertTrue(files.requests.isEmpty())
    }

    @Test
    fun `why the last session ended is shown once`() {
        val reason = UiText.Res(R.string.session_error_files_account_missing)
        session.signOutReason.value = reason

        assertEquals(reason, viewModel().uiState.value.refusal)
        assertNull(session.signOutReason.value)
        assertNull(viewModel().uiState.value.refusal)
    }

    private companion object {
        const val NO_SUCH_ROUTE_BODY =
            """{"ocs":{"meta":{"status":"failure","statuscode":998,"message":"Invalid query, please check the syntax."},"data":[]}}"""
    }
}

private class FakeLoginSession : LoginSession {
    override val signOutReason = MutableStateFlow<UiText?>(null)
    val filesSignIns = CopyOnWriteArrayList<StoredAccount.FilesApp>()

    override fun clearSignOutReason() {
        signOutReason.value = null
    }

    override suspend fun onLoginSuccess(
        host: String,
        loginName: String,
        appPassword: String,
    ): Boolean = error("not used")

    @Volatile var filesStored = true

    override suspend fun onFilesAppLoginSuccess(account: StoredAccount.FilesApp): Boolean {
        filesSignIns += account
        return filesStored
    }

    val filesRefusals = CopyOnWriteArrayList<StoredAccount.FilesApp>()

    override suspend fun onFilesAppLoginRefused(account: StoredAccount.FilesApp) {
        filesRefusals += account
    }
}
