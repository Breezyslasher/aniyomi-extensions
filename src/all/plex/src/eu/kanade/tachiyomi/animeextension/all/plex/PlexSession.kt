package eu.kanade.tachiyomi.animeextension.all.plex

import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import eu.kanade.tachiyomi.AppInfo
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Everything about talking to plex.tv and finding a reachable server:
 * sign-in (password, token or plex.tv/link PIN), the server list, and
 * picking the best connection (local, then remote, then relay), the same
 * order the Vita_plex client uses.
 */
class PlexSession(
    private val preferences: SharedPreferences,
    baseClient: OkHttpClient,
) {
    /** Client without the auth interceptor, for plex.tv and connection probes. */
    private val plainClient = baseClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val probeClient = baseClient.newBuilder()
        .connectTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(PROBE_TIMEOUT_SECONDS + 2, TimeUnit.SECONDS)
        .build()

    val clientId: String by lazy {
        preferences.getString(CLIENT_ID_KEY, null)?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString().also {
                preferences.edit().putString(CLIENT_ID_KEY, it).apply()
            }
    }

    val plexHeaders: Headers by lazy {
        Headers.Builder().apply {
            add("Accept", "application/json")
            add("X-Plex-Client-Identifier", clientId)
            add("X-Plex-Product", PRODUCT)
            add("X-Plex-Version", runCatching { AppInfo.getVersionName() }.getOrDefault("1.0"))
            add("X-Plex-Platform", "Android")
            add("X-Plex-Platform-Version", Build.VERSION.RELEASE ?: "")
            add("X-Plex-Device", "Android")
            add("X-Plex-Device-Name", "$PRODUCT (${Build.MODEL ?: "Android"})")
        }.build()
    }

    // ============================== Account ===============================

    private val manualToken get() = preferences.getString(Plex.TOKEN_KEY, "")!!.trim()
    private val username get() = preferences.getString(Plex.USERNAME_KEY, "")!!.trim()
    private val password get() = preferences.getString(Plex.PASSWORD_KEY, "")!!

    val canReLogin get() = manualToken.isEmpty() && username.isNotEmpty() && password.isNotEmpty()

    val hasAccount get() =
        manualToken.isNotEmpty() || cachedAccountToken.isNotEmpty() ||
            (username.isNotEmpty() && password.isNotEmpty())

    private val cachedAccountToken get() = preferences.getString(ACCOUNT_TOKEN_KEY, "")!!

    /** The plex.tv account token, signing in with the saved credentials when needed. Empty if none. */
    @Synchronized
    fun accountToken(): String {
        manualToken.ifEmpty { null }?.let { return it }
        cachedAccountToken.ifEmpty { null }?.let { return it }
        if (username.isEmpty() || password.isEmpty()) return ""
        return signIn(username, password).also {
            preferences.edit().putString(ACCOUNT_TOKEN_KEY, it).apply()
        }
    }

    private fun signIn(login: String, password: String): String {
        val body = FormBody.Builder()
            .add("login", login)
            .add("password", password)
            .build()
        val response = plainClient.newCall(
            POST("$PLEX_TV/api/v2/users/signin", plexHeaders, body),
        ).execute()

        if (response.code == 401) {
            response.close()
            throw IOException("Plex sign-in failed: wrong username or password (accounts with 2FA: use \"Link with plex.tv/link\")")
        }
        return response.parseAs<SignInDto>().authToken
            ?: throw IOException("Plex sign-in failed")
    }

    fun requestPin(): PinDto {
        val body = FormBody.Builder().add("strong", "false").build()
        return plainClient.newCall(POST("$PLEX_TV/api/v2/pins", plexHeaders, body))
            .execute().parseAs<PinDto>()
    }

    /** Returns the account token once the PIN was entered at plex.tv/link, else null. */
    fun checkPin(pin: PinDto): String? {
        val result = plainClient.newCall(GET("$PLEX_TV/api/v2/pins/${pin.id}", plexHeaders))
            .execute().parseAs<PinDto>()
        val token = result.authToken?.takeIf { it.isNotBlank() } ?: return null
        preferences.edit()
            .putString(ACCOUNT_TOKEN_KEY, token)
            .apply()
        clearServerConnection()
        return token
    }

    fun clearAccount() {
        preferences.edit().remove(ACCOUNT_TOKEN_KEY).apply()
        clearServerConnection()
    }

    // =============================== Servers ==============================

    fun fetchServers(): List<ResourceDto> {
        val token = accountToken().ifEmpty { throw IOException("Sign in to Plex in the extension settings.") }
        val headers = plexHeaders.newBuilder().add("X-Plex-Token", token).build()
        val resources = plainClient.newCall(
            GET("$PLEX_TV/api/v2/resources?includeHttps=1&includeRelay=1&includeIPv6=0", headers),
        ).execute().parseAs<List<ResourceDto>>()

        return resources.filter { it.isServer }.also { servers ->
            val cache = servers.map { ServerCache(it.clientIdentifier, serverLabel(it)) }
            preferences.edit().putString(SERVERS_CACHE_KEY, JSON.encodeToString(cache)).apply()
        }
    }

    private fun serverLabel(server: ResourceDto) = buildString {
        append(server.name)
        if (!server.owned && !server.sourceTitle.isNullOrBlank()) {
            append(" (shared by ${server.sourceTitle})")
        }
    }

    val cachedServers: List<ServerCache>
        get() = runCatching {
            JSON.decodeFromString<List<ServerCache>>(preferences.getString(SERVERS_CACHE_KEY, "[]")!!)
        }.getOrDefault(emptyList())

    // ============================= Connection =============================

    private val manualAddress get() = preferences.getString(Plex.ADDRESS_KEY, "")!!.trim().trimEnd('/')

    val hasManualAddress get() = manualAddress.isNotEmpty()

    /** The server URL in use, without any network access. Empty if not resolved yet. */
    val currentServerUrl: String
        get() = manualAddress.ifEmpty { preferences.getString(SERVER_URL_KEY, "")!! }

    val machineIdentifier: String get() = preferences.getString(SERVER_MACHINE_KEY, "")!!

    /** The server URL, finding a reachable connection when none is known yet. */
    fun serverUrl(): String {
        currentServerUrl.ifEmpty { null }?.let { return it }
        resolveConnection()
        return currentServerUrl.ifEmpty { throw IOException("Could not reach the Plex server") }
    }

    /** The token the media server accepts (for shared servers this differs from the account token). */
    fun serverToken(): String {
        preferences.getString(SERVER_TOKEN_KEY, "")!!.ifEmpty { null }?.let { return it }
        if (manualAddress.isEmpty()) {
            resolveConnection()
            preferences.getString(SERVER_TOKEN_KEY, "")!!.ifEmpty { null }?.let { return it }
        }
        return accountToken()
    }

    fun clearServerConnection() {
        preferences.edit()
            .remove(SERVER_URL_KEY)
            .remove(SERVER_TOKEN_KEY)
            .apply()
    }

    /**
     * Forgets [failedUrl] if it is still the saved address. Requests that fail
     * together then trigger one search, not one each.
     */
    @Synchronized
    fun forgetServerUrl(failedUrl: String) {
        if (preferences.getString(SERVER_URL_KEY, "") == failedUrl) {
            preferences.edit().remove(SERVER_URL_KEY).commit()
        }
    }

    @Synchronized
    private fun resolveConnection() {
        if (manualAddress.isNotEmpty()) return
        if (preferences.getString(SERVER_URL_KEY, "")!!.isNotEmpty()) return

        val servers = fetchServers()
        if (servers.isEmpty()) throw IOException("No Plex servers found on this account")

        val selectedId = preferences.getString(Plex.SERVER_KEY, "")!!
        val server = servers.firstOrNull { it.clientIdentifier == selectedId }
            ?: servers.firstOrNull { it.owned }
            ?: servers.first()
        val token = server.accessToken ?: accountToken()

        val candidates = server.connections
            .sortedWith(compareBy({ !it.local }, { it.relay }))
            .flatMap { listOfNotNull(it.uri.trimEnd('/'), plexDirectFallbackUrl(it.uri)) }
            .distinct()

        val working = probeAll(candidates, token)
            ?: throw IOException("Could not reach Plex server \"${server.name}\" on any of its addresses")

        Log.i(LOG_TAG, "Using Plex server ${server.name} at $working")
        preferences.edit()
            .putString(SERVER_URL_KEY, working)
            .putString(SERVER_TOKEN_KEY, token)
            .putString(SERVER_MACHINE_KEY, server.clientIdentifier)
            .apply()
    }

    /**
     * Tries every address at once and returns the first one in [candidates]
     * order (local, remote, relay) that answered. Waiting is bounded by the
     * slowest address ahead of the winner, not by the sum of all timeouts.
     */
    private fun probeAll(candidates: List<String>, token: String): String? {
        if (candidates.isEmpty()) return null
        val executor = Executors.newFixedThreadPool(candidates.size.coerceAtMost(MAX_PARALLEL_PROBES))
        return try {
            val results = candidates.map { url -> executor.submit(Callable { probe(url, token) }) }
            candidates.indices.firstOrNull { i ->
                runCatching { results[i].get(PROBE_TIMEOUT_SECONDS + 3, TimeUnit.SECONDS) }.getOrDefault(false)
            }?.let { candidates[it] }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun probe(url: String, token: String): Boolean {
        if (url.toHttpUrlOrNull() == null) return false
        val headers = plexHeaders.newBuilder().add("X-Plex-Token", token).build()
        return runCatching {
            probeClient.newCall(GET("$url/identity", headers)).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    companion object {
        const val PLEX_TV = "https://plex.tv"
        const val PRODUCT = "Aniyomi"
        private const val PROBE_TIMEOUT_SECONDS = 5L
        private const val MAX_PARALLEL_PROBES = 8
        private const val LOG_TAG = "PlexSession"

        private const val CLIENT_ID_KEY = "client_id"
        private const val ACCOUNT_TOKEN_KEY = "account_token"
        private const val SERVER_URL_KEY = "server_url"
        private const val SERVER_TOKEN_KEY = "server_token"
        private const val SERVER_MACHINE_KEY = "server_machine_id"
        private const val SERVERS_CACHE_KEY = "servers_cache"
    }
}

/**
 * Adds the X-Plex-* headers and the right token to every request and signs in
 * again on a 401. When the saved server address stops answering, it finds a
 * working one and sends the request again there.
 */
class PlexInterceptor(private val session: PlexSession) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val isPlexTv = original.url.host.endsWith("plex.tv")

        val response = try {
            chain.proceed(original.withPlexAuth(isPlexTv))
        } catch (e: IOException) {
            val oldBase = session.currentServerUrl
            // A cancelled request (a cover scrolled out of view) says nothing about the server.
            if (isPlexTv || chain.call().isCanceled() || !e.isConnectionFailure() ||
                oldBase.isEmpty() || !original.url.toString().startsWith(oldBase) || session.hasManualAddress
            ) {
                throw e
            }
            session.forgetServerUrl(oldBase)
            val newBase = runCatching { session.serverUrl() }.getOrNull()
            if (newBase == null || newBase == oldBase) throw e
            val moved = original.newBuilder()
                .url(newBase + original.url.toString().removePrefix(oldBase))
                .build()
            chain.proceed(moved.withPlexAuth(isPlexTv = false))
        }

        if (response.code == 401 && session.canReLogin) {
            response.close()
            session.clearAccount()
            return chain.proceed(original.withPlexAuth(isPlexTv))
        }
        return response
    }

    private fun IOException.isConnectionFailure(): Boolean = when (this) {
        is ConnectException, is UnknownHostException, is NoRouteToHostException -> true

        // Connect timeouts only: a slow read (a transcode starting up) is not a dead address.
        is SocketTimeoutException -> message?.contains("connect", ignoreCase = true) == true

        else -> false
    }

    private fun Request.withPlexAuth(isPlexTv: Boolean): Request {
        val builder = newBuilder()
        session.plexHeaders.forEach { (name, value) ->
            if (header(name) == null) builder.header(name, value)
        }
        if (header("X-Plex-Token") == null && url.queryParameter("X-Plex-Token") == null) {
            val token = if (isPlexTv) session.accountToken() else session.serverToken()
            if (token.isNotEmpty()) builder.header("X-Plex-Token", token)
        }
        return builder.build()
    }
}
