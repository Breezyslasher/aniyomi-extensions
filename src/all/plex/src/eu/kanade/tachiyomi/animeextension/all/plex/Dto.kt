package eu.kanade.tachiyomi.animeextension.all.plex

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// ============================== plex.tv ===============================

@Serializable
data class SignInDto(
    val authToken: String? = null,
)

@Serializable
data class PinDto(
    val id: Long,
    val code: String,
    val authToken: String? = null,
    val expiresIn: Int? = null,
)

@Serializable
data class ResourceDto(
    val name: String,
    val clientIdentifier: String,
    val provides: String = "",
    val accessToken: String? = null,
    val owned: Boolean = false,
    val sourceTitle: String? = null,
    val connections: List<ConnectionDto> = emptyList(),
) {
    val isServer get() = provides.split(",").any { it.trim() == "server" }
}

@Serializable
data class ConnectionDto(
    val uri: String,
    val local: Boolean = false,
    val relay: Boolean = false,
)

// ============================ Media server ============================

@Serializable
data class ContainerResponse(
    @SerialName("MediaContainer") val mediaContainer: MediaContainer,
)

@Serializable
data class MediaContainer(
    val size: Int = 0,
    val totalSize: Int? = null,
    val offset: Int? = null,
    val machineIdentifier: String? = null,
    @SerialName("Metadata") val metadata: List<MetadataDto> = emptyList(),
    @SerialName("Directory") val directory: List<DirectoryDto> = emptyList(),
)

@Serializable
data class DirectoryDto(
    val key: String,
    val title: String,
    val type: String? = null,
)

@Serializable
data class TagDto(
    val tag: String,
)

@Serializable
data class MetadataDto(
    val ratingKey: String,
    val key: String? = null,
    val type: String,
    val title: String = "",
    val titleSort: String? = null,
    val originalTitle: String? = null,
    val summary: String? = null,
    val year: Int? = null,
    val thumb: String? = null,
    val parentThumb: String? = null,
    val grandparentThumb: String? = null,
    val studio: String? = null,
    val contentRating: String? = null,
    val index: Int? = null,
    val parentIndex: Int? = null,
    val parentTitle: String? = null,
    val grandparentTitle: String? = null,
    val grandparentRatingKey: String? = null,
    val originallyAvailableAt: String? = null,
    val addedAt: Long? = null,
    val lastViewedAt: Long? = null,
    val rating: Double? = null,
    val audienceRating: Double? = null,
    val duration: Long? = null,
    val leafCount: Int? = null,
    val childCount: Int? = null,
    @SerialName("Genre") val genres: List<TagDto> = emptyList(),
    @SerialName("Director") val directors: List<TagDto> = emptyList(),
    @SerialName("Writer") val writers: List<TagDto> = emptyList(),
    @SerialName("Role") val roles: List<TagDto> = emptyList(),
    @SerialName("Media") val media: List<MediaDto> = emptyList(),
)

@Serializable
data class MediaDto(
    val id: Long? = null,
    val bitrate: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    val videoResolution: String? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val container: String? = null,
    @SerialName("Part") val parts: List<PartDto> = emptyList(),
)

@Serializable
data class PartDto(
    val id: Long? = null,
    val key: String,
    val file: String? = null,
    val size: Long? = null,
    @SerialName("Stream") val streams: List<StreamDto> = emptyList(),
)

@Serializable
data class StreamDto(
    val id: Long? = null,
    val streamType: Int,
    val key: String? = null,
    val codec: String? = null,
    val language: String? = null,
    val languageCode: String? = null,
    val displayTitle: String? = null,
    val extendedDisplayTitle: String? = null,
    val title: String? = null,
)

/** Cached copy of a library section, kept in the preferences for filters and the settings screen. */
@Serializable
data class SectionCache(
    val key: String,
    val title: String,
    val type: String,
)

/** Cached copy of a server, kept in the preferences for the settings screen. */
@Serializable
data class ServerCache(
    val id: String,
    val name: String,
)
