package com.megamaced.crate.data.auth

import com.megamaced.crate.R
import com.megamaced.crate.data.api.FilesAppException
import com.megamaced.crate.data.api.FilesAppHttpException
import com.megamaced.crate.data.api.FilesAppProblem
import com.megamaced.crate.testing.FakeFilesAppClient
import com.megamaced.crate.testing.filesAccount
import com.megamaced.crate.testing.filesAppAnswer
import com.megamaced.crate.util.UiText
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Whether an account picked from the Nextcloud Files app may sign in, asked through the Files app. */
class FilesAccountCheckTest {
    private val files = FakeFilesAppClient()
    private val loginFlow = NextcloudLoginFlow(files)
    private val account = filesAccount()

    private fun check(account: StoredAccount.FilesApp = this.account) = runBlocking { loginFlow.checkFilesAccount(account) }

    private fun refused(
        id: Int,
        vararg args: Any,
    ) = FilesAccountCheck.Refused(UiText.Res(id, args.toList()))

    @Test
    fun `Crate answering for the account lets it sign in`() {
        files.answer = { filesAppAnswer(ME_BODY, "Content-Type" to "application/json") }

        assertEquals(FilesAccountCheck.Usable, check())

        val (asked, request) = files.requests.single()
        assertEquals(account, asked)
        assertEquals("/ocs/v2.php/apps/crate/api/v1/me", request.path)
    }

    @Test
    fun `an answer that isn't Crate's refuses the sign-in`() {
        // A proxy's sign-in page in front of the server, and an OCS failure.
        files.answer = { filesAppAnswer("<html>Sign in</html>", "Content-Type" to "text/html") }
        assertEquals(refused(R.string.error_unexpected_response), check())
        files.answer = { filesAppAnswer("""{"ocs":{"meta":{"statuscode":997},"data":[]}}""") }
        assertEquals(refused(R.string.error_unexpected_response), check())

        files.answer = { throw FilesAppHttpException(404, NO_SUCH_ROUTE_BODY) }
        assertEquals(refused(R.string.login_error_crate_missing), check())

        files.answer = { throw FilesAppHttpException(403, "") }
        assertEquals(refused(R.string.login_error_server_returned, 403), check())
    }

    @Test
    fun `a server that redirects Crate is sent to sign in with its address`() {
        for (code in listOf(301, 302, 307, 308)) {
            files.answer = { throw FilesAppHttpException(code, "") }
            assertEquals(code.toString(), refused(R.string.login_error_files_redirected), check())
        }
    }

    @Test
    fun `a grant the server or the Files app refuses refuses the sign-in`() {
        files.answer = { throw FilesAppHttpException(401, "") }
        assertEquals(refused(R.string.login_error_files_account_unauthorised), check())

        for (problem in listOf(FilesAppProblem.AccessRevoked, FilesAppProblem.AccountMissing, FilesAppProblem.NotInstalled)) {
            files.answer = { throw FilesAppException(problem) }
            assertEquals(problem.name, refused(R.string.login_error_files_access_refused), check())
        }

        files.answer = { throw FilesAppException(FilesAppProblem.Outdated) }
        assertEquals(refused(R.string.error_files_app_outdated), check())
    }

    @Test
    fun `a check that can't be made doesn't hold up the sign-in`() {
        files.answer = { throw FilesAppException(FilesAppProblem.NotResponding) }
        assertEquals(FilesAccountCheck.Inconclusive, check())

        files.answer = { throw IOException("Connection reset") }
        assertEquals(FilesAccountCheck.Inconclusive, check())

        // A server down for maintenance or failing.
        for (code in listOf(500, 503, 599)) {
            files.answer = { throw FilesAppHttpException(code, "") }
            assertEquals(code.toString(), FilesAccountCheck.Inconclusive, check())
        }
    }

    @Test
    fun `only an HTTPS account is asked`() {
        assertEquals(refused(R.string.login_error_files_account_not_https), check(account.copy(host = "http://cloud.example.com")))
        assertTrue(files.requests.isEmpty())
    }

    @Test
    fun `only a refused account has a reason not to sign in`() =
        runBlocking {
            files.answer = { throw FilesAppHttpException(401, "") }
            assertEquals(UiText.Res(R.string.login_error_files_account_unauthorised), loginFlow.refusalFor(account))

            files.answer = { throw FilesAppException(FilesAppProblem.NotResponding) }
            assertNull(loginFlow.refusalFor(account))
            files.answer = { throw FilesAppHttpException(503, "") }
            assertNull(loginFlow.refusalFor(account))
            files.answer = { filesAppAnswer(ME_BODY) }
            assertNull(loginFlow.refusalFor(account))
            // Nothing is forgotten here; the sign-in screen asks the session to.
            assertEquals(0, files.forgotten.get())
            assertTrue(files.forgottenAccounts.isEmpty())
        }

    private companion object {
        const val ME_BODY = """{"ocs":{"meta":{"status":"ok","statuscode":200},"data":{"userId":"alice"}}}"""
        const val NO_SUCH_ROUTE_BODY =
            """{"ocs":{"meta":{"status":"failure","statuscode":998,"message":"Invalid query, please check the syntax."},"data":[]}}"""
    }
}
