package com.megamaced.crate.data.api

import android.content.ContextWrapper
import com.megamaced.crate.testing.filesAccount
import com.megamaced.crate.testing.filesAppAnswer
import com.nextcloud.android.sso.exceptions.NextcloudApiNotRespondingException
import com.nextcloud.android.sso.exceptions.NextcloudFilesAppAccountNotFoundException
import com.nextcloud.android.sso.exceptions.NextcloudHttpRequestFailedException
import com.nextcloud.android.sso.model.SingleSignOnAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class SsoFilesAppClientTest {
    // The library only reads its own strings from it, which the unit-test
    // android.jar answers with null.
    private val context = ContextWrapper(null)
    private val library = FakeSsoLibrary()
    private val client = SsoFilesAppClient(library)
    private val account = filesAccount()
    private val request = FilesAppRequest("GET", "/ocs/v2.php/apps/crate/api/v1/me", emptyList(), emptyMap(), null)
    private val notCanceled = { false }

    /** The grant the Files app gave this app for [account], as the library stores it. */
    private fun grant(
        url: String = account.host,
        userId: String = account.userId,
        type: String = account.accountType,
        token: String = "token",
    ) = SingleSignOnAccount(account.accountName, userId, token, url, type)

    private fun problemOf(block: () -> Unit): FilesAppProblem = assertThrows(FilesAppException::class.java, block).problem

    @Test
    fun `the grant for the session's account carries its requests over one connection`() {
        library.grants[account.accountName] = grant(url = "${account.host}/")

        client.execute(account, request, notCanceled)
        client.execute(account, request, notCanceled)

        assertEquals(
            2,
            library.connections
                .single()
                .performed
                .get(),
        )
    }

    @Test
    fun `a grant for another server, user or Files app is never used`() {
        val others =
            listOf(
                grant(url = "https://other.example.com/nextcloud"),
                grant(url = "http://cloud.example.com/nextcloud"),
                grant(userId = "bob"),
                grant(type = "nextcloud.beta"),
            )
        for (other in others) {
            library.grants[account.accountName] = other

            assertEquals(
                other.url + " " + other.userId + " " + other.type,
                FilesAppProblem.AccessRevoked,
                problemOf {
                    client.execute(account, request, notCanceled)
                },
            )
        }
        assertTrue(library.connections.isEmpty())
    }

    @Test
    fun `nothing is sent over plain HTTP, whatever the session recorded`() {
        val insecure = account.copy(host = "http://cloud.example.com/nextcloud")
        library.grants[account.accountName] = grant(url = insecure.host)

        assertEquals(FilesAppProblem.AccessRevoked, problemOf { client.execute(insecure, request, notCanceled) })
        assertTrue(library.connections.isEmpty())
    }

    @Test
    fun `a new grant for the account replaces the connection`() {
        library.grants[account.accountName] = grant()
        client.execute(account, request, notCanceled)

        library.grants[account.accountName] = grant(token = "new token")
        client.execute(account, request, notCanceled)

        assertTrue(library.connections[0].closed)
        assertEquals(2, library.connections.size)
    }

    @Test
    fun `losing this app's grant asks for access again, but an account gone from the Files app signs out`() {
        // The library holds no grant it can read for the account.
        assertEquals(FilesAppProblem.AccessRevoked, problemOf { client.execute(account, request, notCanceled) })
        assertTrue(library.connections.isEmpty())

        // The Files app itself no longer has the account.
        library.grants[account.accountName] = grant()
        library.answer = { throw NextcloudFilesAppAccountNotFoundException(context, account.accountName) }
        assertEquals(FilesAppProblem.AccountMissing, problemOf { client.execute(account, request, notCanceled) })
    }

    @Test
    fun `a grant is held only when it is for the session's account and can be read`() {
        assertFalse(client.holdsGrantFor(account))
        library.grants[account.accountName] = grant(userId = "bob")
        assertFalse(client.holdsGrantFor(account))
        library.grants[account.accountName] = grant()
        assertTrue(client.holdsGrantFor(account))
        library.onGrant = { throw IllegalArgumentException("bad base-64") }
        assertFalse(client.holdsGrantFor(account))
    }

    @Test
    fun `an unreadable grant asks for access again`() {
        library.grants[account.accountName] = grant()
        // What the library lets through from a stored value it can't decode.
        for (malformed in listOf(IllegalArgumentException("bad base-64"), ClassCastException())) {
            library.onGrant = { throw malformed }

            assertEquals(malformed.toString(), FilesAppProblem.AccessRevoked, problemOf { client.execute(account, request, notCanceled) })
        }
        assertTrue(library.connections.isEmpty())
    }

    @Test
    fun `a call cancelled while its grant is found never reaches the Files app`() {
        library.grants[account.accountName] = grant()
        val canceled = AtomicBoolean()
        // Cancelled by a new grant, say, which the lookup then finds.
        library.onGrant = { canceled.set(true) }

        val failure = assertThrows(IOException::class.java) { client.execute(account, request, canceled::get) }

        assertFalse(failure is FilesAppException)
        assertTrue(library.connections.isEmpty())
    }

    @Test
    fun `a call cancelled while the Files app binds never reaches it, and keeps the connection`() {
        library.grants[account.accountName] = grant()
        val canceled = AtomicBoolean()
        val binding = CountDownLatch(1)
        val bound = CountDownLatch(1)
        library.onAwaitBound = {
            binding.countDown()
            bound.await(5, TimeUnit.SECONDS)
        }
        val outcome = CompletableFuture<Throwable?>()
        thread { outcome.complete(runCatching { client.execute(account, request, canceled::get) }.exceptionOrNull()) }
        assertTrue(binding.await(5, TimeUnit.SECONDS))

        canceled.set(true)
        bound.countDown()

        val failure = outcome.get(5, TimeUnit.SECONDS)
        assertTrue(failure is IOException && failure !is FilesAppException)
        assertEquals(
            0,
            library.connections
                .single()
                .performed
                .get(),
        )
        // The next request goes over the same connection.
        library.onAwaitBound = {}
        client.execute(account, request, notCanceled)
        assertEquals(
            1,
            library.connections
                .single()
                .performed
                .get(),
        )
    }

    @Test
    fun `a connection that failed is replaced by the next request`() {
        library.grants[account.accountName] = grant()

        // The Files app not binding in time.
        library.onAwaitBound = { throw NextcloudApiNotRespondingException(context) }
        assertEquals(FilesAppProblem.NotResponding, problemOf { client.execute(account, request, notCanceled) })
        assertEquals(0, library.connections[0].performed.get())
        assertTrue(library.connections[0].closed)
        library.onAwaitBound = {}

        // One the library gave up on fails in ways it doesn't describe.
        library.answer = { throw NullPointerException() }
        assertThrows(IOException::class.java) { client.execute(account, request, notCanceled) }
        assertTrue(library.connections[1].closed)

        library.answer = { filesAppAnswer("{}") }
        client.execute(account, request, notCanceled)
        assertEquals(3, library.connections.size)
        assertFalse(library.connections[2].closed)
    }

    @Test
    fun `a connection that failed twice at once is replaced once`() {
        library.grants[account.accountName] = grant()
        // Two requests wait on one connection for the Files app to bind.
        val bothWaiting = CountDownLatch(2)
        val releaseFirst = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        library.onAwaitBound = {
            bothWaiting.countDown()
            (if (Thread.currentThread().name == "first") releaseFirst else releaseSecond).await(5, TimeUnit.SECONDS)
            throw NextcloudApiNotRespondingException(context)
        }
        val first = thread(name = "first") { runCatching { client.execute(account, request, notCanceled) } }
        val second = thread(name = "second") { runCatching { client.execute(account, request, notCanceled) } }
        assertTrue(bothWaiting.await(5, TimeUnit.SECONDS))
        library.onAwaitBound = {}

        // The first gives up; the next request connects afresh.
        releaseFirst.countDown()
        first.join(5_000)
        client.execute(account, request, notCanceled)
        // The second giving up later leaves the new connection alone.
        releaseSecond.countDown()
        second.join(5_000)
        client.execute(account, request, notCanceled)

        assertEquals(2, library.connections.size)
        assertTrue(library.connections[0].closed)
        assertFalse(library.connections[1].closed)
        assertEquals(2, library.connections[1].performed.get())
    }

    @Test
    fun `an answer from the server keeps the connection`() {
        library.grants[account.accountName] = grant()
        library.answer = { throw NextcloudHttpRequestFailedException(context, 404, null) }

        assertThrows(FilesAppHttpException::class.java) { client.execute(account, request, notCanceled) }
        assertThrows(FilesAppHttpException::class.java) { client.execute(account, request, notCanceled) }

        assertFalse(library.connections.single().closed)
    }

    @Test
    fun `a Files app that has gone is told apart from one that is slow`() {
        library.grants[account.accountName] = grant()
        library.answer = { throw NextcloudApiNotRespondingException(context) }
        library.installed = false

        assertEquals(FilesAppProblem.NotInstalled, problemOf { client.execute(account, request, notCanceled) })
    }

    @Test
    fun `forgetting one account drops only its grant, and its connection`() {
        val bob = account.copy(accountName = "bob@cloud.example.com", userId = "bob")
        library.grants[account.accountName] = grant()
        library.grants[bob.accountName] = SingleSignOnAccount(bob.accountName, bob.userId, "token", bob.host, bob.accountType)
        client.execute(account, request, notCanceled)

        client.forget(bob)
        assertEquals(setOf(account.accountName), library.grants.keys)
        assertFalse(library.connections.single().closed)

        client.forget(account)
        assertTrue(library.grants.isEmpty())
        assertTrue(library.connections.single().closed)
    }

    @Test
    fun `forgetting waits for a request finding its grant, and leaves no connection behind`() {
        library.grants[account.accountName] = grant()
        val lookingUp = CountDownLatch(1)
        val carryOn = CountDownLatch(1)
        library.onGrant = {
            lookingUp.countDown()
            carryOn.await(5, TimeUnit.SECONDS)
        }
        val requesting = thread { runCatching { client.execute(account, request, notCanceled) } }
        assertTrue(lookingUp.await(5, TimeUnit.SECONDS))
        library.onGrant = {}

        val forgetting = thread { client.forget() }
        // Until forget() waits for the request, or has run past it.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (forgetting.state != Thread.State.BLOCKED && forgetting.isAlive && System.nanoTime() < deadline) Thread.yield()
        carryOn.countDown()
        requesting.join(5_000)
        forgetting.join(5_000)

        assertTrue(library.grants.isEmpty())
        assertTrue(library.connections.all { it.closed })
        // And the next request finds nothing to connect with.
        assertEquals(FilesAppProblem.AccessRevoked, problemOf { client.execute(account, request, notCanceled) })
        assertTrue(library.connections.all { it.closed })
    }
}

private class FakeSsoLibrary : SsoLibrary {
    val grants = ConcurrentHashMap<String, SingleSignOnAccount>()
    val connections = CopyOnWriteArrayList<FakeConnection>()

    @Volatile var installed = true

    @Volatile var onGrant: () -> Unit = {}

    @Volatile var answer: (FilesAppRequest) -> FilesAppResponse = { filesAppAnswer("{}") }

    @Volatile var onAwaitBound: (isCanceled: () -> Boolean) -> Unit = {}

    // The hook runs once the grant has been read.
    override fun grant(accountName: String): SingleSignOnAccount? = grants[accountName].also { onGrant() }

    override fun clearGrants() = grants.clear()

    override fun clearGrant(accountName: String) {
        grants.remove(accountName)
    }

    override fun isInstalled(accountType: String): Boolean = installed

    override fun connect(grant: SingleSignOnAccount): FilesAppConnection = FakeConnection().also { connections += it }

    inner class FakeConnection : FilesAppConnection {
        val performed = AtomicInteger()

        @Volatile var closed = false

        override fun awaitBound(isCanceled: () -> Boolean) = onAwaitBound(isCanceled)

        override fun perform(request: FilesAppRequest): FilesAppResponse {
            performed.incrementAndGet()
            return answer(request)
        }

        override fun close() {
            closed = true
        }
    }
}
