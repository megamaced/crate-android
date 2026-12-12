package com.megamaced.crate.testing

import com.megamaced.crate.data.api.FilesAppClient
import com.megamaced.crate.data.api.FilesAppRequest
import com.megamaced.crate.data.api.FilesAppResponse
import com.megamaced.crate.data.auth.StoredAccount
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * A Files app that answers every request with [answer], keeping what it was
 * asked. Requests arrive on OkHttp's threads.
 */
class FakeFilesAppClient(
    var answer: (FilesAppRequest) -> FilesAppResponse = { filesAppAnswer("{}") },
) : FilesAppClient {
    val requests = CopyOnWriteArrayList<Pair<StoredAccount.FilesApp, FilesAppRequest>>()
    val forgotten = AtomicInteger()

    /** Whether the latest request's call has been cancelled. */
    @Volatile var isCanceled: () -> Boolean = { false }

    override fun execute(
        account: StoredAccount.FilesApp,
        request: FilesAppRequest,
        isCanceled: () -> Boolean,
    ): FilesAppResponse {
        requests += account to request
        this.isCanceled = isCanceled
        return answer(request)
    }

    @Volatile var holdsGrant = true

    override fun holdsGrantFor(account: StoredAccount.FilesApp) = holdsGrant

    override fun forget() {
        forgotten.incrementAndGet()
    }

    val forgottenAccounts = CopyOnWriteArrayList<StoredAccount.FilesApp>()

    override fun forget(account: StoredAccount.FilesApp) {
        forgottenAccounts += account
    }
}

fun filesAppAnswer(
    body: String,
    vararg headers: Pair<String, String>,
) = FilesAppResponse(headers.toList(), body.byteInputStream())

/** A Files-app account as the stable Nextcloud Files app grants it. */
fun filesAccount(host: String = "https://cloud.example.com/nextcloud") =
    StoredAccount.FilesApp(host = host, accountName = "alice@cloud.example.com", userId = "alice", accountType = "nextcloud")
