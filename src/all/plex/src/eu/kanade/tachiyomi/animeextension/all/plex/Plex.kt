package eu.kanade.tachiyomi.animeextension.all.plex

import android.app.AlertDialog
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.widget.Toast
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.UnmeteredSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import keiyoushi.utils.getPreferences
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import rx.Single
import rx.schedulers.Schedulers
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID

class Plex(private val suffix: String) : ConfigurableAnimeSource, AnimeHttpSource(), UnmeteredSource {

    internal val preferences: SharedPreferences by lazy { getPreferences() }

    private val displayName by lazy { preferences.getString(PREF_CUSTOM_LABEL_KEY, suffix)!!.ifBlank { suffix } }

    override val name by lazy { "Plex ($displayName)" }

    override val lang = "all"

    override val supportsLatest = true

    override val id by lazy {
        val key = "plex" + (if (suffix == "1") "" else " ($suffix)") + "/all/$versionId"
        val bytes = MessageDigest.getInstance("MD5").digest(key.toByteArray())
        (0..7).map { bytes[it].toLong() and 0xff shl 8 * (7 - it) }.reduce(Long::or) and Long.MAX_VALUE
    }

    private val session by lazy { PlexSession(preferences, network.client) }

    /** Only reads what is cached: never touches the network, so it is safe on the main thread. */
    override val baseUrl: String
        get() = session.currentServerUrl

    /** The server URL, connecting first if needed. Call off the main thread. */
    private fun server(): String = session.serverUrl()

    override val client by lazy {
        network.client.newBuilder()
            .addInterceptor(PlexInterceptor(session))
            .dns(Dns.SYSTEM)
            .build()
    }

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request =
        libraryRequest(page, sectionKey(null), "titleSort", unwatched = false, query = null)

    override fun popularAnimeParse(response: Response): AnimesPage = parseLibraryPage(response)

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request {
        val section = sectionKey(null)
        // For shows, sort by the newest episode so shows with new episodes come first.
        val sort = if (sectionType(section) == "show") "episode.addedAt:desc" else "addedAt:desc"
        return libraryRequest(page, section, sort, unwatched = false, query = null)
    }

    override fun latestUpdatesParse(response: Response): AnimesPage = parseLibraryPage(response)

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val libraryFilter = filters.filterIsInstance<LibraryFilter>().firstOrNull()
        val sortFilter = filters.filterIsInstance<SortFilter>().firstOrNull()
        val unwatched = filters.filterIsInstance<UnwatchedFilter>().firstOrNull()?.state ?: false

        val section = sectionKey(libraryFilter?.selectedKey)
        val sort = sortFilter?.toQuery() ?: "titleSort"

        return libraryRequest(page, section, sort, unwatched, query.trim().ifEmpty { null })
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseLibraryPage(response)

    private fun libraryRequest(page: Int, section: String, sort: String, unwatched: Boolean, query: String?): Request {
        val url = "${server()}/library/sections/$section/all".toHttpUrl().newBuilder().apply {
            addQueryParameter("sort", sort)
            addQueryParameter("includeGuids", "0")
            addQueryParameter("X-Plex-Container-Start", ((page - 1) * PAGE_SIZE).toString())
            addQueryParameter("X-Plex-Container-Size", PAGE_SIZE.toString())
            if (unwatched) addQueryParameter("unwatched", "1")
            if (query != null) addQueryParameter("title", query)
        }.build()
        return GET(url, headers)
    }

    private fun parseLibraryPage(response: Response): AnimesPage {
        val start = response.request.url.queryParameter("X-Plex-Container-Start")?.toIntOrNull() ?: 0
        val container = response.parseAs<ContainerResponse>().mediaContainer
        val animes = container.metadata.map { it.toSAnime() }
        val total = container.totalSize ?: (start + container.size)
        return AnimesPage(animes, start + container.size < total && container.size > 0)
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList {
        val sections = cachedSections
        return AnimeFilterList(
            if (sections.isEmpty()) {
                AnimeFilter.Header("Open the extension settings to load libraries")
            } else {
                LibraryFilter(sections, selectedSectionKey)
            },
            SortFilter(),
            UnwatchedFilter(),
        )
    }

    private class LibraryFilter(val sections: List<SectionCache>, default: String) : AnimeFilter.Select<String>(
        "Library",
        sections.map { it.title }.toTypedArray(),
        sections.indexOfFirst { it.key == default }.coerceAtLeast(0),
    ) {
        val selectedKey get() = sections.getOrNull(state)?.key
    }

    private class SortFilter : AnimeFilter.Sort(
        "Sort by",
        SORT_OPTIONS.map { it.first }.toTypedArray(),
        Selection(0, true),
    ) {
        fun toQuery(): String {
            val selection = state ?: return "titleSort"
            val field = SORT_OPTIONS[selection.index].second
            return if (selection.ascending) field else "$field:desc"
        }
    }

    private class UnwatchedFilter : AnimeFilter.CheckBox("Unwatched only")

    // =========================== Anime Details ============================

    override fun animeDetailsRequest(anime: SAnime): Request = GET(server() + anime.url, headers)

    override fun animeDetailsParse(response: Response): SAnime {
        val item = response.parseAs<ContainerResponse>().mediaContainer.metadata.first()
        return item.toSAnime()
    }

    override fun getAnimeUrl(anime: SAnime): String {
        val key = anime.url.substringAfterLast("/")
        val machine = session.machineIdentifier
        val encodedKey = URLEncoder.encode("/library/metadata/$key", "UTF-8")
        return if (machine.isNotEmpty()) {
            "https://app.plex.tv/desktop/#!/server/$machine/details?key=$encodedKey"
        } else {
            "$baseUrl/web/index.html#!/details?key=$encodedKey"
        }
    }

    private fun MetadataDto.toSAnime(): SAnime = SAnime.create().also { anime ->
        anime.url = "/library/metadata/$ratingKey"
        anime.title = title
        anime.thumbnail_url = imageUrl(thumb ?: parentThumb ?: grandparentThumb)
        anime.genre = genres.joinToString { it.tag }.ifBlank { null }
        anime.author = studio
        anime.artist = directors.joinToString { it.tag }.ifBlank { null }
        anime.status = when (type) {
            "movie" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
        anime.description = buildString {
            summary?.takeIf { it.isNotBlank() }?.let { append(it.trim()) }
            val extra = listOfNotNull(
                year?.let { "Year: $it" },
                contentRating?.let { "Rated: $it" },
                originalTitle?.takeIf { it.isNotBlank() && it != title }?.let { "Original title: $it" },
                childCount?.takeIf { type == "show" }?.let { "Seasons: $it" },
                leafCount?.takeIf { type == "show" }?.let { "Episodes: $it" },
                duration?.takeIf { type == "movie" }?.let { "Runtime: ${it.formatDuration()}" },
            )
            if (extra.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(extra.joinToString("\n"))
            }
        }.ifBlank { null }
        anime.initialized = true
    }

    private fun imageUrl(path: String?): String? {
        path ?: return null
        val base = baseUrl.ifEmpty { return null }
        return "$base/photo/:/transcode".toHttpUrl().newBuilder()
            .addQueryParameter("url", path)
            .addQueryParameter("width", "400")
            .addQueryParameter("height", "600")
            .addQueryParameter("minSize", "1")
            .build().toString()
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request = GET(server() + anime.url, headers)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val item = response.parseAs<ContainerResponse>().mediaContainer.metadata.first()

        val episodes = when (item.type) {
            "show", "season" -> {
                val path = if (item.type == "show") "allLeaves" else "children"
                client.newCall(GET("${server()}/library/metadata/${item.ratingKey}/$path", headers))
                    .execute()
                    .parseAs<ContainerResponse>()
                    .mediaContainer.metadata
                    .filter { it.type == "episode" }
            }
            else -> listOf(item)
        }

        // Regular seasons in order, specials (season 0) after them.
        val sorted = episodes.sortedWith(
            compareBy<MetadataDto>(
                { (it.parentIndex ?: 1) == 0 },
                { it.parentIndex ?: 1 },
                { it.index ?: 0 },
            ),
        )
        val multiSeason = sorted.map { it.parentIndex }.distinct().size > 1
        val showDetails = preferences.getBoolean(PREF_EP_DETAILS_KEY, PREF_EP_DETAILS_DEFAULT)

        return sorted.mapIndexed { position, ep ->
            SEpisode.create().apply {
                url = "/library/metadata/${ep.ratingKey}"
                name = ep.episodeName(multiSeason)
                episode_number = if (ep.type == "episode") {
                    if (multiSeason) (position + 1).toFloat() else (ep.index ?: (position + 1)).toFloat()
                } else {
                    1F
                }
                date_upload = ep.addedAt?.times(1000)
                    ?: ep.originallyAvailableAt?.let { DATE_FORMAT.tryParse(it) }
                    ?: 0L
                scanlator = if (showDetails) ep.extraDetails() else null
            }
        }.reversed()
    }

    private fun MetadataDto.episodeName(multiSeason: Boolean): String {
        if (type != "episode") return if (type == "movie") "Movie" else title
        val number = buildString {
            if (multiSeason || (parentIndex ?: 1) != 1) {
                append("S").append(parentIndex ?: 0).append(" ")
            }
            append("E").append(index ?: 0)
        }
        return if (title.isBlank()) number else "$number - $title"
    }

    private fun MetadataDto.extraDetails(): String? {
        val media = media.firstOrNull()
        return listOfNotNull(
            media?.videoResolution?.let { if (it.all(Char::isDigit)) "${it}p" else it.uppercase() },
            duration?.formatDuration(),
            media?.parts?.firstOrNull()?.size?.formatBytes(),
        ).joinToString(" • ").ifBlank { null }
    }

    private fun SimpleDateFormat.tryParse(date: String): Long? = runCatching { parse(date)?.time }.getOrNull()

    // ============================ Video Links =============================

    override fun videoListRequest(episode: SEpisode): Request = GET(server() + episode.url, headers)

    override fun videoListParse(response: Response): List<Video> {
        val item = response.parseAs<ContainerResponse>().mediaContainer.metadata.first()
        val serverUrl = server()
        val token = session.serverToken()
        val playerHeaders = Headers.Builder().apply {
            session.plexHeaders.forEach { (name, value) -> if (name != "Accept") add(name, value) }
            if (token.isNotEmpty()) add("X-Plex-Token", token)
        }.build()

        fun HttpUrl.Builder.withToken() = apply {
            if (token.isNotEmpty()) addQueryParameter("X-Plex-Token", token)
        }

        val videos = mutableListOf<Video>()

        item.media.forEachIndexed { mediaIndex, media ->
            val part = media.parts.firstOrNull() ?: return@forEachIndexed

            val subtitles = part.streams
                .filter { it.streamType == STREAM_SUBTITLE && !it.key.isNullOrBlank() }
                .map { stream ->
                    val url = "$serverUrl${stream.key}".toHttpUrl().newBuilder().withToken().build().toString()
                    Track(url, stream.extendedDisplayTitle ?: stream.displayTitle ?: stream.language ?: "Subtitle")
                }

            // Original file, played directly.
            val directUrl = "$serverUrl${part.key}".toHttpUrl().newBuilder().withToken().build().toString()
            val sourceLabel = buildString {
                append("Original")
                media.videoResolution?.let {
                    append(" - ").append(if (it.all(Char::isDigit)) "${it}p" else it.uppercase())
                }
                media.videoCodec?.let { append(" ").append(it.uppercase()) }
                media.bitrate?.let { append(" (").append(it.formatKbps()).append(")") }
                if (item.media.size > 1) append(" [Version ${mediaIndex + 1}]")
            }
            videos += Video(directUrl, sourceLabel, directUrl, subtitleTracks = subtitles, headers = playerHeaders)

            if (!preferences.getBoolean(PREF_TRANSCODE_KEY, PREF_TRANSCODE_DEFAULT)) return@forEachIndexed

            // Transcoded HLS streams at the qualities below the source.
            val sourceHeight = media.height ?: Int.MAX_VALUE
            val sourceBitrate = media.bitrate ?: Long.MAX_VALUE
            Constants.QUALITIES_LIST
                .filter { it.height <= sourceHeight && it.videoBitrate < sourceBitrate }
                .forEach { quality ->
                    val url = transcodeUrl(serverUrl, item.ratingKey, mediaIndex, quality).withToken().build().toString()
                    val label = "Transcode - ${quality.description}" +
                        if (item.media.size > 1) " [Version ${mediaIndex + 1}]" else ""
                    videos += Video(url, label, url, subtitleTracks = subtitles, headers = playerHeaders)
                }
        }

        return videos
    }

    /** /video/:/transcode/universal/start.m3u8, built the way the Vita_plex client builds it. */
    private fun transcodeUrl(serverUrl: String, ratingKey: String, mediaIndex: Int, quality: Quality): HttpUrl.Builder {
        val subtitles = if (preferences.getBoolean(PREF_BURN_SUB_KEY, PREF_BURN_SUB_DEFAULT)) "burn" else "none"
        val profileExtra = "add-transcode-target(type=videoProfile&context=streaming&protocol=hls" +
            "&container=mpegts&videoCodec=h264&audioCodec=aac)" +
            "+add-limitation(scope=videoCodec&scopeName=h264&type=upperBound&name=video.width&value=${quality.width})" +
            "+add-limitation(scope=videoCodec&scopeName=h264&type=upperBound&name=video.height&value=${quality.height})"

        return "$serverUrl/video/:/transcode/universal/start.m3u8".toHttpUrl().newBuilder().apply {
            addQueryParameter("path", "/library/metadata/$ratingKey")
            addQueryParameter("mediaIndex", mediaIndex.toString())
            addQueryParameter("partIndex", "0")
            addQueryParameter("protocol", "hls")
            addQueryParameter("fastSeek", "1")
            addQueryParameter("directPlay", "0")
            addQueryParameter("directStream", "1")
            addQueryParameter("directStreamAudio", "1")
            addQueryParameter("videoQuality", "100")
            addQueryParameter("videoBitrate", quality.videoBitrate.toString())
            addQueryParameter("maxVideoBitrate", quality.videoBitrate.toString())
            addQueryParameter("videoResolution", "${quality.width}x${quality.height}")
            addQueryParameter("audioBoost", "100")
            addQueryParameter("subtitles", subtitles)
            addQueryParameter("session", UUID.randomUUID().toString())
            addQueryParameter("X-Plex-Session-Identifier", UUID.randomUUID().toString())
            addQueryParameter("X-Plex-Client-Identifier", session.clientId)
            addQueryParameter("X-Plex-Product", PlexSession.PRODUCT)
            addQueryParameter("X-Plex-Platform", "Android")
            addQueryParameter("X-Plex-Device", "Android")
            addQueryParameter("X-Plex-Client-Profile-Name", "Generic")
            addQueryParameter("X-Plex-Client-Profile-Extra", profileExtra)
        }
    }

    override fun List<Video>.sort(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.quality.contains(quality) }
                .thenByDescending { it.quality.startsWith("Original") },
        )
    }

    // ============================= Libraries ==============================

    private val cachedSections: List<SectionCache>
        get() = runCatching {
            JSON.decodeFromString<List<SectionCache>>(preferences.getString(SECTIONS_CACHE_KEY, "[]")!!)
        }.getOrDefault(emptyList())

    private val selectedSectionKey get() = preferences.getString(MEDIALIB_KEY, "")!!

    /** The library to browse: the filter's, else the one in the settings, else the first video library. */
    private fun sectionKey(fromFilter: String?): String {
        fromFilter?.let { return it }
        selectedSectionKey.ifEmpty { null }?.let { return it }
        val sections = cachedSections.ifEmpty { fetchSections() }
        return sections.firstOrNull()?.key
            ?: throw Exception("No movie or TV show libraries found on the Plex server.")
    }

    private fun sectionType(key: String): String? = cachedSections.firstOrNull { it.key == key }?.type

    private fun fetchSections(): List<SectionCache> {
        val sections = client.newCall(GET("${server()}/library/sections", headers)).execute()
            .parseAs<ContainerResponse>().mediaContainer.directory
            .filter { it.type in VIDEO_SECTION_TYPES }
            .map { SectionCache(it.key, it.title, it.type!!) }
        preferences.edit().putString(SECTIONS_CACHE_KEY, JSON.encodeToString(sections)).apply()
        return sections
    }

    init {
        // Refresh the server and library lists in the background for the settings screen.
        if (session.hasAccount || session.currentServerUrl.isNotEmpty()) {
            Single.fromCallable {
                if (session.hasAccount) runCatching { session.fetchServers() }
                fetchSections()
            }
                .subscribeOn(Schedulers.io())
                .observeOn(Schedulers.io())
                .subscribe({}, { Log.e(LOG_TAG, "Failed to refresh Plex libraries", it) })
        }
    }

    // ============================ Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        if (suffix == "1") {
            ListPreference(screen.context).apply {
                key = EXTRA_SOURCES_COUNT_KEY
                title = "Number of sources"
                summary = "Number of Plex sources to create (one per server or account). There will always be at least one."
                entries = EXTRA_SOURCES_ENTRIES
                entryValues = EXTRA_SOURCES_ENTRIES
                setDefaultValue(EXTRA_SOURCES_COUNT_DEFAULT)
                setOnPreferenceChangeListener { _, _ ->
                    Toast.makeText(screen.context, "Restart Aniyomi to apply new setting.", Toast.LENGTH_LONG).show()
                    true
                }
            }.also(screen::addPreference)
        }

        screen.addEditTextPreference(
            title = "Source display name",
            default = suffix,
            summary = displayName.ifBlank { "Here you can change the source displayed suffix" },
            key = PREF_CUSTOM_LABEL_KEY,
            restartRequired = true,
        )

        SwitchPreferenceCompat(screen.context).apply {
            key = "link_account"
            title = "Link with plex.tv/link"
            summary = "Tap to sign in with a code instead of a password (works with two-factor authentication)"
            setDefaultValue(false)
            setOnPreferenceChangeListener { _, _ ->
                startPinLogin(screen)
                false // Only an action: the switch itself never changes.
            }
        }.also(screen::addPreference)

        val username = preferences.getString(USERNAME_KEY, "")!!
        screen.addEditTextPreference(
            title = "Plex username or email",
            default = "",
            summary = username.ifBlank { "Or sign in with your plex.tv username and password" },
            key = USERNAME_KEY,
            restartRequired = true,
        ) { session.clearAccount() }

        val password = preferences.getString(PASSWORD_KEY, "")!!
        screen.addEditTextPreference(
            title = "Plex password",
            default = "",
            summary = if (password.isBlank()) "Your plex.tv password" else "•".repeat(password.length),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            key = PASSWORD_KEY,
            restartRequired = true,
        ) { session.clearAccount() }

        screen.addEditTextPreference(
            title = "Plex token (optional)",
            default = "",
            summary = "An X-Plex-Token to use instead of signing in",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            key = TOKEN_KEY,
            restartRequired = true,
        ) { session.clearAccount() }

        val servers = session.cachedServers
        ListPreference(screen.context).apply {
            key = SERVER_KEY
            title = "Server"
            summary = if (servers.isEmpty()) {
                "Sign in, then restart Aniyomi to load your servers."
            } else {
                "%s"
            }
            entries = servers.map { it.name }.toTypedArray()
            entryValues = servers.map { it.id }.toTypedArray()
            setDefaultValue("")
            setEnabled(servers.isNotEmpty())
            setOnPreferenceChangeListener { _, _ ->
                session.clearServerConnection()
                preferences.edit().remove(MEDIALIB_KEY).remove(SECTIONS_CACHE_KEY).apply()
                Toast.makeText(screen.context, "Restart Aniyomi to apply new setting.", Toast.LENGTH_LONG).show()
                true
            }
        }.also(screen::addPreference)

        screen.addEditTextPreference(
            title = "Server address (optional)",
            default = "",
            summary = preferences.getString(ADDRESS_KEY, "")!!.ifBlank {
                "Use this address instead of finding the server automatically, e.g. http://192.168.1.10:32400"
            },
            dialogMessage = "Leave empty to connect automatically. The address must not end with a forward slash.",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            validate = { it.toHttpUrlOrNull() != null && !it.endsWith("/") },
            validationMessage = "The URL is invalid, malformed, or ends with a slash",
            key = ADDRESS_KEY,
            restartRequired = true,
        ) { session.clearServerConnection() }

        val sections = cachedSections
        ListPreference(screen.context).apply {
            key = MEDIALIB_KEY
            title = "Default library"
            summary = if (sections.isEmpty()) {
                "Could not load libraries. Check the settings above and restart Aniyomi."
            } else {
                "%s"
            }
            entries = sections.map { it.title }.toTypedArray()
            entryValues = sections.map { it.key }.toTypedArray()
            setDefaultValue("")
            setEnabled(sections.isNotEmpty())
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            summary = "%s\n'Original' plays the file as is, without transcoding."
            entries = arrayOf("Original") + Constants.QUALITIES_LIST.map { it.description }
            entryValues = entries
            setDefaultValue(PREF_QUALITY_DEFAULT)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_TRANSCODE_KEY
            title = "Offer transcoded streams"
            summary = "List lower-quality streams transcoded by the server, next to the original file."
            setDefaultValue(PREF_TRANSCODE_DEFAULT)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_BURN_SUB_KEY
            title = "Burn in subtitles when transcoding"
            summary = "Burns the subtitle selected in Plex into transcoded streams. Does not affect 'Original'."
            setDefaultValue(PREF_BURN_SUB_DEFAULT)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_EP_DETAILS_KEY
            title = "Show episode details"
            summary = "Show resolution, runtime and file size in the scanlator field."
            setDefaultValue(PREF_EP_DETAILS_DEFAULT)
        }.also(screen::addPreference)
    }

    private fun startPinLogin(screen: PreferenceScreen) {
        val context = screen.context
        val mainHandler = Handler(Looper.getMainLooper())
        fun toast(message: String) = mainHandler.post { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }

        Thread {
            val pin = try {
                session.requestPin()
            } catch (e: Exception) {
                toast("Could not reach plex.tv: ${e.message}")
                return@Thread
            }

            var cancelled = false
            mainHandler.post {
                AlertDialog.Builder(context)
                    .setTitle("Link your Plex account")
                    .setMessage("Go to plex.tv/link and enter this code:\n\n${pin.code}\n\nThis window closes by itself once the code is entered.")
                    .setNegativeButton(android.R.string.cancel) { _, _ -> cancelled = true }
                    .setOnDismissListener { cancelled = true }
                    .show()
                    .also { dialog -> pinDialog = dialog }
            }

            val deadline = System.currentTimeMillis() + (pin.expiresIn ?: 900) * 1000L
            while (!cancelled && System.currentTimeMillis() < deadline) {
                Thread.sleep(PIN_POLL_MS)
                val token = runCatching { session.checkPin(pin) }.getOrNull() ?: continue
                if (token.isNotEmpty()) {
                    mainHandler.post { pinDialog?.dismiss() }
                    runCatching { session.fetchServers() }
                    runCatching { fetchSections() }
                    toast("Plex account linked. Restart Aniyomi to load your servers and libraries.")
                    return@Thread
                }
            }
        }.start()
    }

    @Volatile
    private var pinDialog: AlertDialog? = null

    companion object {
        private const val PAGE_SIZE = 30
        private const val PIN_POLL_MS = 2000L
        private const val STREAM_SUBTITLE = 3
        private const val LOG_TAG = "Plex"

        private val VIDEO_SECTION_TYPES = setOf("movie", "show")
        private val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd", Locale.US)

        private val SORT_OPTIONS = listOf(
            "Title" to "titleSort",
            "Date added" to "addedAt",
            "Release date" to "originallyAvailableAt",
            "Rating" to "rating",
            "Audience rating" to "audienceRating",
            "Last viewed" to "lastViewedAt",
            "Year" to "year",
        )

        internal const val EXTRA_SOURCES_COUNT_KEY = "extraSourcesCount"
        internal const val EXTRA_SOURCES_COUNT_DEFAULT = "1"
        private val EXTRA_SOURCES_ENTRIES = (1..10).map { it.toString() }.toTypedArray()

        private const val PREF_CUSTOM_LABEL_KEY = "pref_label"

        const val USERNAME_KEY = "username"
        const val PASSWORD_KEY = "password"
        const val TOKEN_KEY = "manual_token"
        const val SERVER_KEY = "server_pref"
        const val ADDRESS_KEY = "host_url"

        private const val MEDIALIB_KEY = "library_pref"
        private const val SECTIONS_CACHE_KEY = "sections_cache"

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "Original"

        private const val PREF_TRANSCODE_KEY = "pref_transcode"
        private const val PREF_TRANSCODE_DEFAULT = true

        private const val PREF_BURN_SUB_KEY = "pref_burn_subs"
        private const val PREF_BURN_SUB_DEFAULT = false

        private const val PREF_EP_DETAILS_KEY = "pref_episode_details"
        private const val PREF_EP_DETAILS_DEFAULT = false
    }
}
