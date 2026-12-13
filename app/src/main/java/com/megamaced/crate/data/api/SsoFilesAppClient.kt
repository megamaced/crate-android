package com.megamaced.crate.data.api

import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.edit
import com.google.gson.Gson
import com.megamaced.crate.data.auth.StoredAccount
import com.megamaced.crate.data.auth.baseUrl
import com.nextcloud.android.sso.AccountImporter
import com.nextcloud.android.sso.FilesAppTypeRegistry
import com.nextcloud.android.sso.QueryParam
import com.nextcloud.android.sso.aidl.NextcloudRequest
import com.nextcloud.android.sso.api.NextcloudAPI
import com.nextcloud.android.sso.exceptions.NextcloudApiNotRespondingException
import com.nextcloud.android.sso.exceptions.NextcloudFilesAppAccountNotFoundException
import com.nextcloud.android.sso.exceptions.NextcloudFilesAppAccountPermissionNotGrantedException
import com.nextcloud.android.sso.exceptions.NextcloudFilesAppNotInstalledException
import com.nextcloud.android.sso.exceptions.NextcloudFilesAppNotSupportedException
import com.nextcloud.android.sso.exceptions.NextcloudHttpRequestFailedException
import com.nextcloud.android.sso.exceptions.NextcloudUnsupportedMethodException
import com.nextcloud.android.sso.exceptions.SSOException
import com.nextcloud.android.sso.exceptions.TokenMismatchException
import com.nextcloud.android.sso.model.SingleSignOnAccount
import dagger.hilt.android.qualifiers.ApplicationContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [FilesAppClient] over Nextcloud's Android-SingleSignOn library. The library
 * keeps the token the Files app granted, by account name, in its own
 * `single-sign-on` preferences; this app stores only which account it uses.
 *
 * Account names leave out the scheme, and the stable, beta and QA Files apps
 * can each hold an account of the same name, so the library's grant is
 * checked against the session's account before every request.
 *
 * One connection to the Files app serves every request. It is rebuilt when
 * the grant changes, and after it fails to connect.
 */
@Singleton
class SsoFilesAppClient internal constructor(
    private val library: SsoLibrary,
) : FilesAppClient {
    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : this(AndroidSsoLibrary(context))

    // Guards the grant lookup and the connection, so forget() can't run
    // between a request finding its grant and connecting with it.
    private val lock = Any()
    private var connection: FilesAppConnection? = null
    private var connectedAs: SingleSignOnAccount? = null

    override fun execute(
        account: StoredAccount.FilesApp,
        request: FilesAppRequest,
        isCanceled: () -> Boolean,
    ): FilesAppResponse {
        val (grant, connection) =
            synchronized(lock) {
                // This app's own copy of the grant, gone or unreadable: access
                // has to be granted again, but the account itself is fine.
                val grant = readGrant(account.accountName) ?: throw FilesAppException(FilesAppProblem.AccessRevoked)
                // A grant picked for another server, user or Files app under
                // the same name: never used, and asked for again.
                if (!grant.isFor(account)) throw FilesAppException(FilesAppProblem.AccessRevoked)
                // The grant found may be one given after the call was cancelled.
                throwIfCanceled(isCanceled)
                grant to connectionFor(grant)
            }
        // The library waits for the Files app to bind inside perform(), out of
        // sight; waiting here first lets a call cancelled meanwhile stop.
        attempt(grant, connection) { connection.awaitBound(isCanceled) }
        throwIfCanceled(isCanceled)
        return attempt(grant, connection) { connection.perform(request) }
    }

    /** The grant the library holds for [accountName], or null when it holds none it can read. */
    private fun readGrant(accountName: String): SingleSignOnAccount? =
        try {
            library.grant(accountName)
        } catch (e: Exception) {
            // The library lets some malformed values through as runtime exceptions.
            Timber.w(e, "Couldn't read the Files app grant")
            null
        }

    /**
     * Runs [block], one step of a request over [connection]. A failure becomes
     * this app's own ([ssoFailure]), and a dead connection is dropped.
     */
    private fun <T> attempt(
        grant: SingleSignOnAccount,
        connection: FilesAppConnection,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (e: Exception) {
            if (e.meansDeadConnection()) retire(connection)
            val failure = ssoFailure(e)
            // A Files app that has gone never answers, which reads as not
            // responding until it is checked for.
            if (failure is FilesAppException &&
                failure.problem == FilesAppProblem.NotResponding &&
                !library.isInstalled(grant.type)
            ) {
                throw FilesAppException(FilesAppProblem.NotInstalled, e)
            }
            throw failure
        }

    /** Under [lock]. */
    private fun connectionFor(grant: SingleSignOnAccount): FilesAppConnection {
        val current = connection
        if (current != null && connectedAs?.sameGrantAs(grant) == true) return current
        disconnect()
        if (!library.isInstalled(grant.type)) throw FilesAppException(FilesAppProblem.NotInstalled)
        return library.connect(grant).also {
            connection = it
            connectedAs = grant
        }
    }

    /**
     * Drops [failed] so the next request connects afresh. The library gives up
     * on a connection whose binding retries ran out, and never answers on it
     * again.
     */
    private fun retire(failed: FilesAppConnection) {
        synchronized(lock) {
            if (connection === failed) disconnect()
        }
    }

    /** Under [lock]. */
    private fun disconnect() {
        connection?.close()
        connection = null
        connectedAs = null
    }

    override fun holdsGrantFor(account: StoredAccount.FilesApp): Boolean =
        synchronized(lock) {
            readGrant(account.accountName)?.isFor(account) == true
        }

    override fun forget() {
        synchronized(lock) {
            disconnect()
            library.clearGrants()
        }
    }

    override fun forget(account: StoredAccount.FilesApp) {
        synchronized(lock) {
            if (connectedAs?.name == account.accountName) disconnect()
            library.clearGrant(account.accountName)
        }
    }
}

/** What [SsoFilesAppClient] uses of the SingleSignOn library and the system. */
internal interface SsoLibrary {
    /** The grant this app holds for [accountName], or null when it holds none. Throws when it can't be read. */
    fun grant(accountName: String): SingleSignOnAccount?

    /** Drops every grant this app holds. */
    fun clearGrants()

    /** Drops the grant this app holds for [accountName], if any. */
    fun clearGrant(accountName: String)

    /** Whether the Files app that owns accounts of [accountType] is installed. */
    fun isInstalled(accountType: String): Boolean

    /** A new connection to the Files app that owns [grant]'s account, carrying requests with [grant]. */
    fun connect(grant: SingleSignOnAccount): FilesAppConnection
}

/** A connection to a Files app. */
internal interface FilesAppConnection {
    /**
     * Waits for the Files app to bind, as [perform] does first, but returns
     * as soon as [isCanceled]. Throws what [perform] would when it doesn't
     * bind in time.
     */
    fun awaitBound(isCanceled: () -> Boolean)

    /** Carries [request]; throws whatever the library raises. */
    fun perform(request: FilesAppRequest): FilesAppResponse

    fun close()
}

private class AndroidSsoLibrary(
    private val context: Context,
) : SsoLibrary {
    override fun grant(accountName: String): SingleSignOnAccount? =
        try {
            AccountImporter.getSingleSignOnAccount(context, accountName)
        } catch (e: NextcloudFilesAppAccountNotFoundException) {
            null
        }

    override fun clearGrants() = AccountImporter.clearAllAuthTokens(context)

    // The library can only drop every grant; one is the preference it keeps
    // under the account's name, with the key its getPrefKeyForAccount() makes.
    override fun clearGrant(accountName: String) =
        AccountImporter.getSharedPreferences(context).edit { remove("PREF_ACCOUNT_STRING$accountName") }

    override fun isInstalled(accountType: String): Boolean = context.hasFilesApp(accountType)

    override fun connect(grant: SingleSignOnAccount): FilesAppConnection {
        val bound = CountDownLatch(1)
        val api =
            NextcloudAPI(
                context,
                grant,
                Gson(),
                object : NextcloudAPI.ApiConnectedListener {
                    override fun onConnected() = bound.countDown()

                    override fun onError(e: Exception) {
                        Timber.w(e, "Couldn't connect to Nextcloud Files")
                    }
                },
            )
        return object : FilesAppConnection {
            // As long as the library waits in perform().
            override fun awaitBound(isCanceled: () -> Boolean) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(BIND_WAIT_SECONDS)
                while (!bound.await(CANCEL_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                    if (isCanceled()) return
                    if (System.nanoTime() - deadline >= 0) throw NextcloudApiNotRespondingException(context)
                }
            }

            override fun perform(request: FilesAppRequest): FilesAppResponse {
                val response = api.performNetworkRequestV2(request.toNextcloudRequest())
                return FilesAppResponse(
                    headers = response.plainHeaders.mapNotNull { header ->
                        header.name?.let { name -> name to header.value.orEmpty() }
                    },
                    body = response.body,
                )
            }

            override fun close() = api.close()
        }
    }

    private companion object {
        const val BIND_WAIT_SECONDS = 10L
        const val CANCEL_POLL_MILLIS = 100L
    }
}

private fun throwIfCanceled(isCanceled: () -> Boolean) {
    if (isCanceled()) throw IOException("Canceled")
}

/** Whether this grant is for [account]: over HTTPS, to its server, as its user, in its Files app. */
internal fun SingleSignOnAccount.isFor(account: StoredAccount.FilesApp): Boolean {
    val grantUrl = url?.toHttpUrlOrNull() ?: return false
    return grantUrl.isHttps &&
        baseUrl(grantUrl.toString()) == baseUrl(account.host) &&
        userId == account.userId &&
        type == account.accountType
}

private fun SingleSignOnAccount.sameGrantAs(other: SingleSignOnAccount): Boolean =
    name == other.name && token == other.token && url == other.url && type == other.type

/**
 * True for a failure of the connection itself rather than an answer that came
 * back over it: the Files app not binding in time, or anything the library
 * didn't describe (its own state after giving up, a dead binder).
 */
private fun Exception.meansDeadConnection(): Boolean = this is NextcloudApiNotRespondingException || this !is SSOException

private fun FilesAppRequest.toNextcloudRequest(): NextcloudRequest =
    NextcloudRequest
        .Builder()
        .setMethod(method)
        .setUrl(path)
        // Serialised to the Files app, so only serialisable collections.
        .setParameter(ArrayList(query.map { (name, value) -> QueryParam(name, value) }))
        .setHeader(HashMap<String, List<String>>().apply { headers.forEach { (name, values) -> put(name, ArrayList(values)) } })
        .apply {
            when (val body = body) {
                is FilesAppBody.Text -> setRequestBody(body.value)
                is FilesAppBody.Bytes -> setRequestBodyAsStream(ByteArrayInputStream(body.value))
                null -> Unit
            }
        }.build()

/**
 * What a failure from the SingleSignOn library means to this app. Everything
 * becomes an [IOException], the only kind an OkHttp interceptor may throw: a
 * Files-app problem as a [FilesAppException], the server's answer as a
 * [FilesAppHttpException], and anything else — a network failure inside the
 * Files app, an error it couldn't describe, its process dying — as a plain
 * network failure. An account the Files app reports missing is gone from the
 * Files app itself; this app's own grant going missing is told apart before a
 * request is sent.
 */
internal fun ssoFailure(e: Throwable): IOException =
    when (e) {
        // The Files app puts the response body in the cause's message.
        is NextcloudHttpRequestFailedException -> FilesAppHttpException(e.statusCode, e.cause?.message)

        is NextcloudFilesAppNotInstalledException -> FilesAppException(FilesAppProblem.NotInstalled, e)

        is NextcloudFilesAppAccountNotFoundException -> FilesAppException(FilesAppProblem.AccountMissing, e)

        is TokenMismatchException -> FilesAppException(FilesAppProblem.AccessRevoked, e)

        is NextcloudFilesAppAccountPermissionNotGrantedException -> FilesAppException(FilesAppProblem.AccessRevoked, e)

        is NextcloudApiNotRespondingException -> FilesAppException(FilesAppProblem.NotResponding, e)

        is NextcloudFilesAppNotSupportedException -> FilesAppException(FilesAppProblem.Outdated, e)

        is NextcloudUnsupportedMethodException -> FilesAppException(FilesAppProblem.Outdated, e)

        is IOException -> e

        else -> IOException("Nextcloud Files request failed", e)
    }

/**
 * Whether a Nextcloud Files app is installed: the one that owns accounts of
 * [accountType], or any of them when that is null. The package names are the
 * library's, and its manifest declares them as queries so they are visible.
 */
fun Context.hasFilesApp(accountType: String? = null): Boolean {
    val types = FilesAppTypeRegistry.getInstance().types
    val candidates =
        if (accountType == null) types else listOf(FilesAppTypeRegistry.getInstance().findByAccountType(accountType))
    return candidates.any { type ->
        try {
            packageManager.getPackageInfo(type.packageId(), 0)
            true
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
    }
}
