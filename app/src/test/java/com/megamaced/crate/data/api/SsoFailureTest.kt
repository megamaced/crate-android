package com.megamaced.crate.data.api

import android.content.ContextWrapper
import com.nextcloud.android.sso.exceptions.NextcloudApiNotRespondingException
import com.nextcloud.android.sso.exceptions.NextcloudFilesAppNotInstalledException
import com.nextcloud.android.sso.exceptions.NextcloudFilesAppNotSupportedException
import com.nextcloud.android.sso.exceptions.NextcloudNetworkException
import com.nextcloud.android.sso.exceptions.SSOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class SsoFailureTest {
    // The library only reads its own strings from it, which the unit-test
    // android.jar answers with null.
    private val context = ContextWrapper(null)

    /** The exception the library raises for what the Files app sent back. */
    private fun fromFilesApp(
        code: String,
        cause: Throwable? = null,
    ): SSOException = SSOException.parseNextcloudCustomException(context, Exception(code, cause))

    private fun problemOf(e: Throwable) = (ssoFailure(e) as FilesAppException).problem

    @Test
    fun `the server's answer carries its status and body`() {
        val failure = ssoFailure(fromFilesApp("CE_5", IllegalStateException("404", Throwable(BODY))))

        failure as FilesAppHttpException
        assertEquals(404, failure.statusCode)
        assertEquals(BODY, failure.body)
    }

    @Test
    fun `each Files-app failure is named`() {
        assertEquals(FilesAppProblem.AccessRevoked, problemOf(fromFilesApp("CE_1")))
        assertEquals(FilesAppProblem.AccountMissing, problemOf(fromFilesApp("CE_2")))
        assertEquals(FilesAppProblem.Outdated, problemOf(fromFilesApp("CE_3")))
        assertEquals(FilesAppProblem.AccessRevoked, problemOf(fromFilesApp("CE_6")))
        assertEquals(FilesAppProblem.NotResponding, problemOf(NextcloudApiNotRespondingException(context)))
        assertEquals(FilesAppProblem.Outdated, problemOf(NextcloudFilesAppNotSupportedException(context)))
        assertEquals(FilesAppProblem.NotInstalled, problemOf(NextcloudFilesAppNotInstalledException(context)))
    }

    @Test
    fun `anything else is a network failure`() {
        val timeout = SocketTimeoutException("timeout")
        assertSame(timeout, ssoFailure(timeout))

        val offline = NextcloudNetworkException(timeout)
        assertTrue(fromFilesApp("Unable to resolve host", java.net.UnknownHostException()) is NextcloudNetworkException)
        for (e in listOf(offline, fromFilesApp("CE_4"), fromFilesApp("something new"), IllegalStateException("binder died"))) {
            val failure = ssoFailure(e)
            assertEquals(e.toString(), IOException::class.java, failure.javaClass)
            assertSame(e, failure.cause)
        }
    }

    private companion object {
        const val BODY = """{"ocs":{"meta":{"statuscode":998},"data":[]}}"""
    }
}
