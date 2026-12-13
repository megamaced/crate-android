package com.megamaced.crate.data.auth

import com.megamaced.crate.R
import com.megamaced.crate.data.api.FilesAppProblem
import com.megamaced.crate.testing.InMemorySharedPreferences
import com.megamaced.crate.testing.filesAccount
import com.megamaced.crate.util.UiText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** The Files-app part of a session's life, and the snapshot requests take of it. */
class SessionStateTest {
    private val prefs = InMemorySharedPreferences()
    private val tokenStore = TokenStore { prefs }
    private val cancelled = AtomicInteger()
    private val state = SessionState(tokenStore) { cancelled.incrementAndGet() }
    private val account = filesAccount()

    /** A sign-in as AccountSequence runs it: a new epoch, then the account stored. */
    private fun signIn(account: StoredAccount = this.account): SessionSnapshot {
        state.claim()
        assertTrue(state.start(account, granted = { true }, publish = {}))
        return state.snapshot()
    }

    private val revoked get() = state.filesAppAccessRevoked.value

    @Test
    fun `a snapshot is the account and epoch of one moment`() {
        val signedIn = signIn()
        assertEquals(account, signedIn.account)
        assertEquals(SessionGeneration.current(), signedIn.epoch)

        val epoch = state.end()!!

        assertEquals(SessionSnapshot(null, epoch, signedIn.grant), state.snapshot())
        assertNotEquals(signedIn.epoch, epoch)
    }

    @Test
    fun `a snapshot sees the session before it ends or after, never halfway`() {
        val before = signIn()
        val seen = AtomicReference<SessionSnapshot>()
        lateinit var reader: Thread
        // A request starting while the stored account is being cleared.
        prefs.beforeCommit = {
            prefs.beforeCommit = {}
            reader = thread { seen.set(state.snapshot()) }
            reader.join(300)
        }

        val epoch = state.end()!!
        reader.join(5_000)

        val snapshot = seen.get()
        assertTrue("$snapshot", snapshot == before || snapshot == SessionSnapshot(null, epoch, before.grant))
    }

    @Test
    fun `a refused grant asks for access again, and keeps the session and its data`() {
        val session = signIn()

        assertNull(state.onFilesAppProblem(session, FilesAppProblem.AccessRevoked))

        assertTrue(revoked)
        assertEquals(session, state.snapshot())
    }

    @Test
    fun `without the Files app or the account in it, the session ends with the reason`() {
        val reasons =
            mapOf(
                FilesAppProblem.NotInstalled to R.string.session_error_files_app_missing,
                FilesAppProblem.AccountMissing to R.string.session_error_files_account_missing,
            )
        for ((problem, reason) in reasons) {
            val session = signIn()

            val end = state.onFilesAppProblem(session, problem)

            assertEquals(SessionEnd(SessionGeneration.current(), UiText.Res(reason)), end)
            assertNotEquals(session.epoch, SessionGeneration.current())
            assertNull(tokenStore.getAccount())
        }
    }

    @Test
    fun `a Files app that is slow or too old leaves the session as it is`() {
        val session = signIn()

        assertNull(state.onFilesAppProblem(session, FilesAppProblem.NotResponding))
        assertNull(state.onFilesAppProblem(session, FilesAppProblem.Outdated))

        assertFalse(revoked)
        assertEquals(session, state.snapshot())
    }

    @Test
    fun `a 401 ends the session, explaining it for a Files-app one`() {
        val files = signIn()
        assertEquals(
            SessionEnd(SessionGeneration.current() + 1, UiText.Res(R.string.session_error_files_app_unauthorised)),
            state.onUnauthorised(files),
        )

        val appPassword = signIn(StoredAccount.AppPassword("https://cloud.example.com", "alice", "app-pass"))
        assertEquals(SessionEnd(SessionGeneration.current() + 1, null), state.onUnauthorised(appPassword))
        assertNull(tokenStore.getAccount())
    }

    @Test
    fun `a report from a session that has ended changes nothing`() {
        val earlier = signIn()
        val signedOut = state.end()

        for (problem in FilesAppProblem.entries) assertNull(problem.name, state.onFilesAppProblem(earlier, problem))
        assertNull(state.onUnauthorised(earlier))
        assertFalse(revoked)
        assertEquals(signedOut, SessionGeneration.current())

        // Nor once someone else has signed in.
        val now = signIn()

        for (problem in FilesAppProblem.entries) assertNull(problem.name, state.onFilesAppProblem(earlier, problem))
        assertNull(state.onUnauthorised(earlier))

        assertFalse(revoked)
        assertEquals(now, state.snapshot())
    }

    @Test
    fun `a failure from before access was granted again changes nothing`() {
        val before = signIn()
        state.onFilesAppProblem(before, FilesAppProblem.AccessRevoked)
        assertTrue(state.onFilesAppAccessGranted(account))
        val after = state.snapshot()
        assertNotEquals(before.grant, after.grant)

        // A late failure under the old grant can neither ask again nor sign out.
        for (problem in FilesAppProblem.entries) assertNull(problem.name, state.onFilesAppProblem(before, problem))
        assertNull(state.onUnauthorised(before))
        assertFalse(revoked)
        assertEquals(after, state.snapshot())

        // One under the new grant still counts.
        state.onFilesAppProblem(after, FilesAppProblem.AccessRevoked)
        assertTrue(revoked)
    }

    @Test
    fun `access granted again is taken only for the same server, user and Files app`() {
        val session = signIn()
        state.onFilesAppProblem(session, FilesAppProblem.AccessRevoked)

        assertFalse(state.onFilesAppAccessGranted(account.copy(host = "https://other.example.com/nextcloud")))
        assertFalse(state.onFilesAppAccessGranted(account.copy(userId = "bob")))
        assertFalse(state.onFilesAppAccessGranted(account.copy(accountType = "nextcloud.beta")))
        assertTrue(revoked)
        assertEquals(session, state.snapshot())

        // The same account, which may come back under a new name.
        assertTrue(state.onFilesAppAccessGranted(account.copy(host = "${account.host}/", accountName = "alice@new")))
        assertFalse(revoked)
        assertEquals(account.copy(accountName = "alice@new"), tokenStore.getAccount())
    }

    @Test
    fun `access granted again without a Files-app session changes nothing`() {
        signIn(StoredAccount.AppPassword("https://cloud.example.com/nextcloud", "alice", "app-pass"))

        assertFalse(state.onFilesAppAccessGranted(account))
    }

    @Test
    fun `a sign-out that lags behind does nothing after the sign-in that followed it`() {
        signIn()
        val effects = CopyOnWriteArrayList<String>()
        // A 401 ends the session, and what follows is held up.
        val lagging = state.onUnauthorised(state.snapshot())!!
        // Meanwhile the user signs in again.
        val signedIn = signIn().epoch
        state.afterTransition(signedIn) { effects += "signed in" }

        state.afterTransition(lagging.epoch) { effects += "lagging sign-out" }

        assertEquals(listOf("signed in"), effects)
    }

    @Test
    fun `what follows a sign-out finishes before what follows the sign-in after it`() {
        signIn()
        val signedOut = state.end()!!
        val effects = CopyOnWriteArrayList<String>()
        val running = CountDownLatch(1)
        val carryOn = CountDownLatch(1)
        val signingOut =
            thread {
                state.afterTransition(signedOut) {
                    running.countDown()
                    carryOn.await(5, TimeUnit.SECONDS)
                    effects += "signed out"
                }
            }
        assertTrue(running.await(5, TimeUnit.SECONDS))

        val signingIn =
            thread {
                val signedIn = signIn().epoch
                state.afterTransition(signedIn) { effects += "signed in" }
            }
        waitUntilBlockedOrDone(signingIn)
        carryOn.countDown()
        signingOut.join(5_000)
        signingIn.join(5_000)

        assertEquals(listOf("signed out", "signed in"), effects)
    }

    @Test
    fun `a sign-in that runs into a sign-out's clean-up fails cleanly, and can be tried again`() {
        // The Files app grants this app holds, which the picker stores before a sign-in starts.
        val grants = ConcurrentHashMap<String, String>()
        signIn()
        grants[account.accountName] = "old token"
        val signedOut = state.end()!!
        val published = CopyOnWriteArrayList<String>()
        val cleaning = CountDownLatch(1)
        val carryOn = CountDownLatch(1)
        val signingOut =
            thread {
                state.afterTransition(signedOut) {
                    cleaning.countDown()
                    carryOn.await(5, TimeUnit.SECONDS)
                    grants.clear()
                    published += "signed out"
                }
            }
        assertTrue(cleaning.await(5, TimeUnit.SECONDS))

        // The account is picked again meanwhile, and its sign-in commits.
        val committed = CompletableFuture<Boolean>()
        val signingIn =
            thread {
                grants[account.accountName] = "new token"
                state.claim()
                committed.complete(state.start(account, granted = { grants.containsKey(account.accountName) }) { published += "signed in" })
            }
        waitUntilBlockedOrDone(signingIn)
        carryOn.countDown()
        signingOut.join(5_000)
        signingIn.join(5_000)

        // Neither signed in without its grant nor half signed in.
        assertFalse(committed.get(5, TimeUnit.SECONDS))
        assertNull(tokenStore.getAccount())
        assertEquals(listOf("signed out"), published)

        // Picking the account again works.
        grants[account.accountName] = "newer token"
        state.claim()
        assertTrue(state.start(account, granted = { grants.containsKey(account.accountName) }) { published += "signed in" })
        assertEquals(account, tokenStore.getAccount())
        assertEquals(listOf("signed out", "signed in"), published)
    }

    @Test
    fun `a refused sign-in's clean-up leaves a grant under the session's account name alone`() {
        val cleaned = CopyOnWriteArrayList<String>()
        // The same name in the beta Files app, and another account.
        val sameName = account.copy(accountType = "nextcloud.beta")
        val other = account.copy(accountName = "bob@cloud.example.com", userId = "bob")

        state.afterRefusal(sameName) { cleaned += "signed out" }
        signIn()
        state.afterRefusal(sameName) { cleaned += "same name" }
        state.afterRefusal(other) { cleaned += "other" }

        assertEquals(listOf("signed out", "other"), cleaned)
    }

    @Test
    fun `a refused sign-in's clean-up waits for a sign-in that is committing`() {
        // The Files app grants this app holds, by account name.
        val grants = ConcurrentHashMap(mapOf(account.accountName to "token"))
        val checking = CountDownLatch(1)
        val carryOn = CountDownLatch(1)
        state.claim()
        val signingIn =
            thread {
                val granted = {
                    checking.countDown()
                    carryOn.await(5, TimeUnit.SECONDS)
                    grants.containsKey(account.accountName)
                }
                state.start(account, granted) {}
            }
        assertTrue(checking.await(5, TimeUnit.SECONDS))

        // An earlier pick under the same name, refused, cleans up meanwhile.
        val cleaning = thread { state.afterRefusal(account.copy(accountType = "nextcloud.beta")) { grants.clear() } }
        waitUntilBlockedOrDone(cleaning)
        carryOn.countDown()
        signingIn.join(5_000)
        cleaning.join(5_000)

        assertEquals(account, tokenStore.getAccount())
        assertEquals(mapOf(account.accountName to "token"), grants)
    }

    @Test
    fun `ending a session that has already ended does nothing`() {
        signIn()
        assertNotNull(state.end())
        val epoch = SessionGeneration.current()
        val cancels = cancelled.get()

        // A second sign-out, say, while the first one's clean-up runs.
        assertNull(state.end())

        assertEquals(epoch, SessionGeneration.current())
        assertEquals(cancels, cancelled.get())
    }

    @Test
    fun `a sign-in taken back leaves no request or report from it`() {
        val taken = signIn()
        val cancels = cancelled.get()

        state.discard()

        assertEquals(cancels + 1, cancelled.get())
        assertNull(tokenStore.getAccount())
        assertNull(state.onFilesAppProblem(taken, FilesAppProblem.AccessRevoked))
        assertFalse(revoked)
    }

    /** Waits until [thread] waits for a lock, or has run past it. */
    private fun waitUntilBlockedOrDone(thread: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (thread.state != Thread.State.BLOCKED && thread.isAlive && System.nanoTime() < deadline) Thread.yield()
    }

    @Test
    fun `every change cancels the calls made before it`() {
        state.claim()
        assertEquals(1, cancelled.get())
        state.start(account, granted = { true }, publish = {})
        assertEquals(2, cancelled.get())
        state.onFilesAppAccessGranted(account)
        assertEquals(3, cancelled.get())
        state.onFilesAppProblem(state.snapshot(), FilesAppProblem.AccountMissing)
        assertEquals(4, cancelled.get())

        // Reading the session, or a report that changes nothing, cancels nothing.
        state.onFilesAppProblem(state.snapshot(), FilesAppProblem.NotResponding)
        assertEquals(4, cancelled.get())
    }
}
