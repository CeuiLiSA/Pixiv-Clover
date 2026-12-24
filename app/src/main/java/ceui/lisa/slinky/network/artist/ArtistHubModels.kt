package ceui.lisa.slinky.network.artist

import ceui.lisa.slinky.models.Illust
import ceui.lisa.slinky.models.Novel
import ceui.lisa.slinky.models.User
import ceui.lisa.slinky.ui.formatRankBadge
import ceui.lisa.slinky.ui.formatRankCount

/**
 * Response payload for `GET /v1/artists/stats`.
 * Collection fields are nullable because Gson bypasses Kotlin default parameters via Unsafe.
 */
data class ArtistHubStatsResponse(
    val ok: Boolean = false,
    val built_at: Long = 0L,
    val total_artists: Int = 0,
    val corpus_total_artists: Int = 0,
    val profiled_artists: Int = 0,
    val accept_request_artists: Int = 0,
    val series_artists: Int = 0,
    val prolific_artists: Int = 0,
    val hero_banners: List<String?>? = null,
    val tool_buckets: List<ArtistHubToolBucket?>? = null,
    val hot_tags: List<ArtistHubHotTag?>? = null,
) {
    fun safeHeroBanners(): List<String> =
        hero_banners.orEmpty().mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }

    fun safeToolBuckets(): List<ArtistHubToolBucket> =
        tool_buckets.orEmpty().mapNotNull { bucket ->
            bucket?.takeIf { !it.key.isNullOrBlank() && !it.label.isNullOrBlank() }
        }

    fun safeHotTags(): List<ArtistHubHotTag> =
        hot_tags.orEmpty().mapNotNull { tag ->
            tag?.takeIf { !it.name.isNullOrBlank() }
        }
}

data class ArtistHubToolBucket(
    val key: String? = null,
    val label: String? = null,
    val count: Int = 0,
) {
    val safeKey: String get() = key.orEmpty()
    val safeLabel: String get() = label.orEmpty()
}

data class ArtistHubHotTag(
    val name: String? = null,
    val artist_count: Int = 0,
    val request_count: Int = 0,
) {
    val safeName: String get() = name.orEmpty()
}

/** Response payload for `GET /v1/artists/directory`. */
data class ArtistHubDirectoryResponse(
    val tab: String? = null,
    val kind: String? = null,
    val sort: String? = null,
    val tag: String? = null,
    val tool: String? = null,
    val accept_request: Boolean = false,
    val has_profile: Boolean = false,
    val r18: Int = 0,
    val ai: String? = null,
    val total: Int = 0,
    val limit: Int = 30,
    val built_at: Long = 0L,
    val next_cursor: String? = null,
    val preview: Boolean? = null,
    val artists: List<ArtistHubItem?>? = null,
)

/** Response payload for `GET /v1/artists/search`. */
data class ArtistHubSearchResponse(
    val q: String? = null,
    val accept_request: Boolean = false,
    val r18: Int = 0,
    val ai: String? = null,
    val total: Int = 0,
    val limit: Int = 30,
    val built_at: Long = 0L,
    val next_cursor: String? = null,
    val artists: List<ArtistHubItem?>? = null,
)

data class ArtistHubItem(
    val user: User? = null,
    val illusts: List<Illust?>? = null,
    val novels: List<Novel?>? = null,
    val profile: ArtistHubProfile? = null,
    val stats: ArtistHubArtistStats? = null,
    val top_tags: List<String?>? = null,
    val badge_text: String? = null,
) {
    fun safeIllusts(): List<Illust> = illusts.orEmpty().filterNotNull()
    fun safeNovels(): List<Novel> = novels.orEmpty().filterNotNull()
    fun safeTopTags(): List<String> = top_tags.orEmpty().mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
}

data class ArtistHubProfile(
    val has_profile: Boolean = false,
    val is_accept_request: Boolean = false,
    val is_premium: Boolean = false,
    val background_image_url: String? = null,
    val comment_snippet: String? = null,
    val twitter_url: String? = null,
    val webpage: String? = null,
    val tool: String? = null,
    val tool_group: String? = null,
    val tablet: String? = null,
    val total_illusts: Int = 0,
    val total_manga: Int = 0,
    val total_novels: Int = 0,
    val total_follow_users: Int = 0,
    val illust_series: Int = 0,
    val novel_series: Int = 0,
)

data class ArtistHubArtistStats(
    val corpus_works: Int = 0,
    val corpus_illusts: Int = 0,
    val corpus_novels: Int = 0,
    val total_bookmarks: Long = 0L,
    val p50_bookmarks: Int = 0,
    val max_bookmarks: Int = 0,
    val latest_work_at: Long? = null,
)

data class ArtistHubViewerKey(
    val uid: Long,
    val r18: Int,
)

enum class ArtistHubTab(val argKey: String) {
    EXPLORE("explore"),
    REQUEST("request"),
    TAGS("tags"),
    ARCHIVE("archive"),
    ;

    companion object {
        fun fromArg(raw: String?): ArtistHubTab =
            entries.firstOrNull { it.argKey == raw } ?: EXPLORE
    }
}

enum class ArtistHubKind(val apiValue: String) {
    ALL("all"),
    ILLUST("illust"),
    MANGA("manga"),
    NOVEL("novel"),
    ;

    companion object {
        fun fromApi(raw: String?): ArtistHubKind =
            entries.firstOrNull { it.apiValue == raw } ?: ALL
    }
}

enum class ArtistHubSort(val apiValue: String) {
    POPULAR("popular"),
    P50("p50"),
    RECENT("recent"),
    PROLIFIC("prolific"),
    ;

    companion object {
        fun fromApi(raw: String?): ArtistHubSort =
            entries.firstOrNull { it.apiValue == raw } ?: POPULAR
    }
}

enum class ArtistHubArchiveLens {
    PROLIFIC,
    SERIES,
    TOOL,
}

/**
 * Immutable query specification for `GET /v1/artists/directory`.
 */
data class ArtistHubQuery(
    val apiTab: String = "all",
    val kind: ArtistHubKind = ArtistHubKind.ALL,
    val sort: ArtistHubSort = ArtistHubSort.POPULAR,
    val tag: String? = null,
    val tool: String? = null,
    val acceptRequest: Boolean = false,
    val hasProfile: Boolean = false,
    val excludeAi: Boolean = false,
) {
    fun hasActiveExploreFilters(): Boolean =
        acceptRequest || hasProfile || excludeAi

    /**
     * Matches `isArtistHubDirectoryPreviewAllowed` on `pixshaft-api`:
     * when `rankGateEnabled=true`, free/PRO users may preview page 1 of default Explore only.
     */
    fun allowsFirstPagePreview(): Boolean =
        apiTab == "all" &&
            kind == ArtistHubKind.ALL &&
            sort == ArtistHubSort.POPULAR &&
            tag.isNullOrBlank() &&
            tool.isNullOrBlank() &&
            !acceptRequest &&
            !hasProfile &&
            !excludeAi

    fun mountKey(uid: Long, r18: Int): String =
        "$uid:$r18:$apiTab:${kind.apiValue}:${sort.apiValue}:${tag.orEmpty()}:${tool.orEmpty()}:$acceptRequest:$hasProfile:$excludeAi"
}

sealed interface ArtistHubStatsState {
    object Loading : ArtistHubStatsState
    data class Ready(val stats: ArtistHubStatsResponse) : ArtistHubStatsState
    data class Error(val message: String) : ArtistHubStatsState
}

internal data class ArtistHubPage(
    val artists: List<ArtistHubItem>,
    val nextCursor: String?,
    val preview: Boolean,
    val total: Int,
)

private val novelPlaceholderPattern =
    Regex("/common/images/(?:novel_thumb|limit_|no_profile)", RegexOption.IGNORE_CASE)

/** Narrowing content rating (e.g. R-18 -> SFW) drops tag selections so R-18 tags never stick in SFW mode. */
internal fun shouldResetTagsOnRatingChange(previousR18: Int, nextR18: Int): Boolean =
    nextR18 < previousR18

/** Returns a real artwork cover URL for a [Novel], excluding Pixiv's generic novel_thumb/limit placeholders. */
internal fun Novel.realCoverUrl(): String? {
    val urls = image_urls ?: return null
    val candidates = listOf(urls.square_medium, urls.medium, urls.large, urls.original)
    return candidates
        .asSequence()
        .mapNotNull { it?.trim() }
        .firstOrNull { it.startsWith("https://") && !novelPlaceholderPattern.containsMatchIn(it) }
}

/** Shared helper ensuring preview binding and tile clicks index the exact same novel list. */
internal fun ArtistHubItem.displayablePreviewNovels(): List<Novel> =
    if (safeIllusts().size >= 3) emptyList() else safeNovels().filter { it.realCoverUrl() != null }

/**
 * Formats localized artist summary metrics from structured [ArtistHubItem.stats] and
 * [ArtistHubItem.profile], avoiding redundant "约稿中" text (the emerald Request badge
 * is displayed separately next to the artist name).
 */
internal fun formatArtistHubMetricsSummary(item: ArtistHubItem): String? {
    val stats = item.stats ?: return item.badge_text?.let(::formatRankBadge)?.takeIf { it.isNotBlank() }
    val profile = item.profile
    val parts = ArrayList<String>(3)
    if (stats.p50_bookmarks >= 500) {
        parts += "中位 ${formatRankCount(stats.p50_bookmarks.toLong())}藏"
    }
    val siteTotal = (profile?.total_illusts ?: 0) + (profile?.total_manga ?: 0) + (profile?.total_novels ?: 0)
    if (profile?.has_profile == true && siteTotal > 0) {
        parts += "收录 ${stats.corpus_works}/$siteTotal 作"
    } else if (stats.corpus_works > 0) {
        parts += "收录 ${stats.corpus_works} 作"
    }
    if ((profile?.illust_series ?: 0) > 0 || (profile?.novel_series ?: 0) > 0) {
        parts += "连载作者"
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}
