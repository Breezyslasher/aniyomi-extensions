package eu.kanade.tachiyomi.animeextension.all.plex

import android.app.AlertDialog
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.widget.Toast
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID

class Plex(private val suffix: String) :
    AnimeHttpSource(),
    ConfigurableAnimeSource,
    UnmeteredSource {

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

    override suspend fun getPopularAnime(page: Int): AnimesPage = browse(page, selectedSections(), SortOrder("titleSort", ascending = true), unwatched = false, query = null)

    override fun popularAnimeRequest(page: Int): Request = throw UnsupportedOperationException()

    override fun popularAnimeParse(response: Response): AnimesPage = throw UnsupportedOperationException()

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = browse(page, selectedSections(), LATEST_SORT, unwatched = false, query = null)

    override fun latestUpdatesRequest(page: Int): Request = throw UnsupportedOperationException()

    override fun latestUpdatesParse(response: Response): AnimesPage = throw UnsupportedOperationException()

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val libraryKey = filters.filterIsInstance<LibraryFilter>().firstOrNull()?.selectedKey
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.toSort() ?: SortOrder("titleSort", ascending = true)
        val unwatched = filters.filterIsInstance<UnwatchedFilter>().firstOrNull()?.state ?: false

        val sections = if (libraryKey != null) {
            allSections().filter { it.key == libraryKey }.ifEmpty { listOf(SectionCache(libraryKey, "", "")) }
        } else {
            selectedSections()
        }

        return browse(page, sections, sort, unwatched, query.trim().ifEmpty { null })
    }

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request = throw UnsupportedOperationException()

    override fun searchAnimeParse(response: Response): AnimesPage = throw UnsupportedOperationException()

    // ============================== Browsing ==============================

    /** A Plex sort field ("titleSort", "addedAt", ...) and its direction. [field] is null for "Latest". */
    private data class SortOrder(val field: String?, val ascending: Boolean)

    private class SectionPage(val items: List<MetadataDto>, val hasMore: Boolean)

    /**
     * One page from each library, fetched in parallel and merged into one list.
     * Plex has no listing across several libraries, so each library is paged on
     * its own and the pages are merged in the same order the server sorted them.
     */
    private suspend fun browse(page: Int, sections: List<SectionCache>, sort: SortOrder, unwatched: Boolean, query: String?): AnimesPage {
        if (sections.isEmpty()) throw Exception("No movie or TV show libraries found on the Plex server.")
        val serverUrl = server()
        // Several libraries share one page, so each one gets its part of it.
        val pageSize = (PAGE_SIZE / sections.size).coerceAtLeast(MIN_SECTION_PAGE_SIZE)

        val pages = coroutineScope {
            sections.map { section ->
                async(Dispatchers.IO) {
                    fetchSectionPage(serverUrl, section, page, pageSize, sort, unwatched, query)
                }
            }.awaitAll()
        }

        val merged = mergePages(pages.map { it.items }, sort)
        return AnimesPage(merged.map { it.toSAnime() }, pages.any { it.hasMore })
    }

    private fun fetchSectionPage(
        serverUrl: String,
        section: SectionCache,
        page: Int,
        pageSize: Int,
        sort: SortOrder,
        unwatched: Boolean,
        query: String?,
    ): SectionPage {
        val sortParam = when {
            // For shows, the newest episode, so shows with new episodes come first.
            sort.field == null -> if (section.type == "show") "episode.addedAt:desc" else "addedAt:desc"

            sort.ascending -> sort.field

            else -> "${sort.field}:desc"
        }
        val start = (page - 1) * pageSize
        val url = "$serverUrl/library/sections/${section.key}/all".toHttpUrl().newBuilder().apply {
            addQueryParameter("sort", sortParam)
            addQueryParameter("includeGuids", "0")
            addQueryParameter("X-Plex-Container-Start", start.toString())
            addQueryParameter("X-Plex-Container-Size", pageSize.toString())
            if (unwatched) addQueryParameter("unwatched", "1")
            if (query != null) addQueryParameter("title", query)
        }.build()

        val container = client.newCall(GET(url, headers)).execute()
            .parseAs<ContainerResponse>().mediaContainer
        val total = container.totalSize ?: (start + container.size)
        return SectionPage(container.metadata, container.size > 0 && start + container.size < total)
    }

    /** Merges lists that are each already sorted by [sort] into one sorted list. */
    private fun mergePages(lists: List<List<MetadataDto>>, sort: SortOrder): List<MetadataDto> {
        if (lists.size == 1) return lists.first()
        val comparator = sort.comparator()
            // No field to compare ("Latest" across shows and movies): take turns.
            ?: return buildList {
                val longest = lists.maxOf { it.size }
                for (i in 0 until longest) lists.forEach { list -> list.getOrNull(i)?.let(::add) }
            }

        val positions = IntArray(lists.size)
        return buildList {
            while (true) {
                var best = -1
                for (i in lists.indices) {
                    val candidate = lists[i].getOrNull(positions[i]) ?: continue
                    if (best == -1 || comparator.compare(candidate, lists[best][positions[best]]) < 0) best = i
                }
                if (best == -1) break
                add(lists[best][positions[best]++])
            }
        }
    }

    private fun SortOrder.comparator(): Comparator<MetadataDto>? {
        val base: Comparator<MetadataDto> = when (field) {
            "titleSort" -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.titleSort ?: it.title }
            "addedAt" -> compareBy { it.addedAt ?: 0L }
            "originallyAvailableAt" -> compareBy { it.originallyAvailableAt ?: "" }
            "rating" -> compareBy { it.rating ?: 0.0 }
            "audienceRating" -> compareBy { it.audienceRating ?: 0.0 }
            "lastViewedAt" -> compareBy { it.lastViewedAt ?: 0L }
            "year" -> compareBy { it.year ?: 0 }
            else -> return null
        }
        return if (ascending) base else base.reversed()
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList {
        val sections = cachedSections
        return AnimeFilterList(
            if (sections.isEmpty()) {
                AnimeFilter.Header("Open the extension settings to load libraries")
            } else {
                LibraryFilter(sections)
            },
            SortFilter(),
            UnwatchedFilter(),
        )
    }

    private class LibraryFilter(val sections: List<SectionCache>) :
        AnimeFilter.Select<String>(
            "Library",
            (listOf("Selected libraries") + sections.map { it.title }).toTypedArray(),
            0,
        ) {
        /** Null for "Selected libraries" (the ones chosen in the settings). */
        val selectedKey get() = if (state == 0) null else sections.getOrNull(state - 1)?.key
    }

    private class SortFilter :
        AnimeFilter.Sort(
            "Sort by",
            SORT_OPTIONS.map { it.first }.toTypedArray(),
            Selection(0, true),
        ) {
        fun toSort(): SortOrder {
            val selection = state ?: return SortOrder("titleSort", ascending = true)
            return SortOrder(SORT_OPTIONS[selection.index].second, selection.ascending)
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

            // Transcoded HLS streams up to the source resolution.
            transcodeQualities(media).forEach { quality ->
                val url = transcodeUrl(serverUrl, item.ratingKey, mediaIndex, quality).withToken().build().toString()
                val label = "Transcode - ${quality.description}" +
                    if (item.media.size > 1) " [Version ${mediaIndex + 1}]" else ""
                videos += Video(url, label, url, subtitleTracks = subtitles, headers = playerHeaders)
            }
        }

        return videos
    }

    /**
     * Transcode qualities worth offering for [media]: every resolution up to the
     * source's (by width or height, so a 1920x800 widescreen file still counts as
     * 1080p), and in each resolution the bitrates below the source's. The lowest
     * bitrate of a resolution is always kept: a low-bitrate 4K HEVC file is still
     * worth turning into 1080p H.264 at a higher bitrate.
     */
    private fun transcodeQualities(media: MediaDto): List<Quality> {
        val sourceWidth = media.width ?: Int.MAX_VALUE
        val sourceHeight = media.height ?: Int.MAX_VALUE
        val sourceBitrate = media.bitrate ?: Long.MAX_VALUE

        return Constants.QUALITIES_LIST
            .filter { it.width <= sourceWidth || it.height <= sourceHeight }
            .groupBy { it.height }
            .flatMap { (_, tier) ->
                tier.filter { it.videoBitrate < sourceBitrate }
                    .ifEmpty { listOf(tier.minBy { it.videoBitrate }) }
            }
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

    /** The library keys chosen in the settings; also reads the single library older versions saved. */
    private val selectedSectionKeys: Set<String>
        get() = preferences.getStringSet(LIBRARIES_KEY, null)
            ?: preferences.getString(OLD_MEDIALIB_KEY, null)?.takeIf { it.isNotBlank() }?.let { setOf(it) }
            ?: emptySet()

    private fun allSections(): List<SectionCache> = cachedSections.ifEmpty { fetchSections() }

    /** The libraries chosen in the settings, or every movie and TV show library when none are. */
    private fun selectedSections(): List<SectionCache> {
        val all = allSections()
        val keys = selectedSectionKeys
        return all.filter { it.key in keys }.ifEmpty { all }
    }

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
            CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
                try {
                    if (session.hasAccount) runCatching { session.fetchServers() }
                    fetchSections()
                } catch (e: Exception) {
                    Log.e(LOG_TAG, "Failed to refresh Plex libraries", e)
                }
            }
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
                preferences.edit().remove(LIBRARIES_KEY).remove(OLD_MEDIALIB_KEY).remove(SECTIONS_CACHE_KEY).apply()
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
        MultiSelectListPreference(screen.context).apply {
            key = LIBRARIES_KEY
            title = "Libraries"
            val chosen = sections.filter { it.key in selectedSectionKeys }
            summary = when {
                sections.isEmpty() -> "Could not load libraries. Check the settings above and restart Aniyomi."
                chosen.isEmpty() -> "All libraries"
                else -> chosen.joinToString { it.title }
            }
            entries = sections.map { it.title }.toTypedArray()
            entryValues = sections.map { it.key }.toTypedArray()
            setDefaultValue(selectedSectionKeys)
            setEnabled(sections.isNotEmpty())
            setOnPreferenceChangeListener { _, newValue ->
                @Suppress("UNCHECKED_CAST")
                val keys = newValue as Set<String>
                summary = sections.filter { it.key in keys }.joinToString { it.title }.ifEmpty { "All libraries" }
                preferences.edit().remove(OLD_MEDIALIB_KEY).apply()
                true
            }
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
        private const val MIN_SECTION_PAGE_SIZE = 10
        private val LATEST_SORT = SortOrder(null, ascending = false)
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

        private const val LIBRARIES_KEY = "libraries_pref"
        private const val OLD_MEDIALIB_KEY = "library_pref"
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
