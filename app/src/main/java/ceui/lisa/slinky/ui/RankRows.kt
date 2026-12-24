package ceui.lisa.slinky.ui

import ceui.lisa.slinky.R
import ceui.lisa.slinky.models.Illust
import ceui.lisa.slinky.models.ModelObject
import ceui.lisa.slinky.models.Novel
import ceui.lisa.slinky.models.ObjectType
import ceui.lisa.slinky.models.UserPreview
import ceui.lisa.slinky.mute.MuteStore
import ceui.lisa.slinky.network.ObjectPool
import ceui.lisa.slinky.network.Util
import ceui.lisa.slinky.network.rank.RankPayload
import ceui.lisa.slinky.network.rank.RankQuery
import ceui.lisa.slinky.network.rank.ShaftRank
import ceui.lisa.slinky.ui.novel.NovelHolder
import com.google.gson.JsonElement
import java.io.Reader
import java.util.Locale
import kotlin.math.roundToLong

internal fun formatRankCount(count: Long): String {
    fun compact(unit: Long, suffix: String) =
        String.format(Locale.ROOT, "%.1f", count.toDouble() / unit).removeSuffix(".0") + suffix

    // Promote at the rounding boundary so 9,999 reads as 1万, not 10千.
    return when {
        count < 1_000 -> count.toString()
        count < 9_950 -> compact(1_000, "千")
        count < 99_999_500 -> compact(10_000, "万")
        else -> compact(100_000_000, "亿")
    }
}

// The server already formats most badge values. Only shorten raw counts with a known unit
// and strip redundant platform branding from rank pills.
private val badgeCount = Regex("""(?<![\d.])\d{4,}(?=\s*(?:作|藏|部|浏览|收藏))""")
private val badgePixivBrand = Regex("""(?<![A-Za-z0-9])pixiv(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
private val extraSpaces = Regex("""\s{2,}""")

internal fun formatRankBadge(raw: String): String {
    val compacted = badgeCount.replace(raw) {
        it.value.toLongOrNull()?.let(::formatRankCount) ?: it.value
    }
    if (!badgePixivBrand.containsMatchIn(compacted)) return compacted.trim()
    return compacted.split('·')
        .mapNotNull { segment ->
            badgePixivBrand.replace(segment, "")
                .replace(extraSpaces, " ")
                .trim()
                .takeIf { it.isNotEmpty() }
        }
        .joinToString(" · ")
}

private class PrimeEntry(val tag: ceui.lisa.slinky.models.Tag?, val file_path: String?, val preview_square_urls: List<String>?)

internal fun readPrimeTags(reader: Reader): List<RankRow.PrimeTag> =
    Util.gson.fromJson(reader, Array<PrimeEntry?>::class.java).mapNotNull { entry ->
        val name = entry?.tag?.name?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        val key = RankQuery.primeKeyPattern.find(entry.file_path.orEmpty())?.value ?: return@mapNotNull null
        RankRow.PrimeTag(key, name, entry.tag.translated_name, entry.preview_square_urls?.firstOrNull())
    }

/** Decode on a worker, then merge viewer flags and publish to ObjectPool on the main thread. */
internal sealed interface RankRow {
    fun item(): SlinkyItem?

    class PrimeTag(val key: String, val name: String, val translation: String?, val cover: String?) : RankRow {
        override fun item(): SlinkyItem? {
            if (MuteStore.isTagMuted(name)) return null
            val title = translation?.takeIf(String::isNotBlank) ?: name
            return RankLink(title, name.takeIf { it != title }, cover = cover) {
                pushFragment(R.id.shaftRankFragment, ShaftRankFragmentArgs(ShaftRank.PRIME.name, key, title).toBundle())
            }
        }
    }

    class PrimeIllustration(val work: Illust) : RankRow {
        override fun item(): SlinkyItem? {
            if (MuteStore.shouldHide(work)) return null
            // Prime serves frozen snapshots. Prefer the current session's work and author.
            val current = ObjectPool.get<Illust>(work.id).value ?: work.withViewerState().let { snapshot ->
                val author = snapshot.user ?: return null
                snapshot.copy(user = ObjectPool.get<ceui.lisa.slinky.models.User>(author.id).value ?: author)
            }
            return if (MuteStore.shouldHide(current)) null else IllustItem(current)
        }
    }

    class Illustration(val work: Illust, val label: String) : RankRow {
        override fun item() = if (MuteStore.shouldHide(work)) null else IllustItem(work.withViewerState(), label)
    }

    class Story(val work: Novel, val label: String) : RankRow {
        override fun item(): SlinkyItem? {
            if (MuteStore.shouldHide(work)) return null
            val novel = work.withViewerState()
            ObjectPool.update(novel)
            return NovelHolder(novel, label)
        }
    }

    class Artist(val preview: UserPreview, val label: String) : RankRow {
        override fun item(): SlinkyItem? {
            if (MuteStore.isUserMuted(preview.user?.id)) return null
            val current = preview.copy(
                user = preview.user?.withViewerState(),
                illusts = preview.illusts.orEmpty().filterNot { MuteStore.shouldHide(it) }
                    .take(3).map { it.withViewerState() },
            )
            ObjectPool.putUserPreview(current)
            return UserPreviewHolder(current, label)
        }
    }

    class Tag(val name: String, val count: Int, val position: Int, val image: String?) : RankRow {
        override fun item() = if (MuteStore.isTagMuted(name)) null else
            RankLink("#$name", "${formatRankCount(count.toLong())} 部作品", position, image) { searchTagImpl(name, false) }
    }

    class Series(
        val seriesId: Long, val title: String, val summary: String, val position: Int,
        val userId: Long?, val novel: Boolean, val cover: ModelObject?,
    ) : RankRow {
        override fun item(): SlinkyItem? {
            if (MuteStore.isUserMuted(userId) || MuteStore.shouldHide(cover)) return null
            val image = when (cover) {
                is Illust -> cover.image_urls?.medium
                is Novel -> cover.image_urls?.findMaxSizeUrl()
                else -> null
            }
            return RankLink(title, summary, position, image) {
                if (novel) onClickNovelSeries(seriesId)
                else pushFragment(R.id.navigation_style_fragment, StyleFragmentArgs(seriesId, ObjectType.ILLUST).toBundle())
            }
        }
    }
}

private inline fun <reified T> JsonElement?.decode(): T? {
    if (this?.isJsonObject != true) return null
    return runCatching { Util.gson.fromJson(this, T::class.java) }.getOrNull()
}

private fun JsonElement?.illust(maxRestrict: Int) = decode<Illust>()?.takeIf {
    it.id > 0 && it.width > 0 && it.height > 0 && it.isPublicSearchResult() && (it.x_restrict ?: 0) <= maxRestrict
}

private fun JsonElement?.novel(maxRestrict: Int) = decode<Novel>()?.takeIf {
    it.id > 0 && it.isPublicSearchResult() &&
        (it.x_restrict ?: if (it.is_x_restricted == true) 1 else 0) <= maxRestrict
}

internal fun RankPayload.rows(query: RankQuery, offset: Int): List<RankRow> {
    val rank = query.rank
    if (rank == ShaftRank.PRIME) return illusts.orEmpty().mapNotNull {
        it.illust(query.restrict)?.takeUnless(Illust::isDisabled)?.let(RankRow::PrimeIllustration)
    }
    if (rank == ShaftRank.TAG) return tags.orEmpty().mapIndexedNotNull { index, tag ->
        val name = tag?.name?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
        RankRow.Tag(name, tag.count, offset + index + 1, tag.preview?.firstOrNull())
    }
    if (user_previews != null) return user_previews.mapIndexedNotNull { index, artist ->
        val user = artist?.user?.takeIf { it.id > 0 } ?: return@mapIndexedNotNull null
        val preview = UserPreview(user = user, illusts = artist.illusts.orEmpty().mapNotNull {
            it.illust(query.restrict)?.takeUnless(Illust::isDisabled)
        })
        val metric = when (rank) {
            ShaftRank.AVERAGE -> "平均收藏 ${formatRankCount(artist.total_bookmarks / artist.work_count.coerceAtLeast(1))}"
            ShaftRank.CONSISTENT -> artist.badge_text?.let(::formatRankBadge).orEmpty()
            else -> "总收藏 ${formatRankCount(artist.total_bookmarks)}"
        }
        RankRow.Artist(preview, "#${offset + index + 1}  $metric")
    }
    return items.orEmpty().mapIndexedNotNull { index, entry ->
        if (entry == null) return@mapIndexedNotNull null
        val position = entry.position.takeIf { it > 0 } ?: (offset + index + 1)
        if (rank == ShaftRank.SERIES) {
            if (entry.series_id <= 0) return@mapIndexedNotNull null
            val cover = if (query.novel) entry.cover_bean.novel(query.restrict) else entry.cover_bean.illust(query.restrict)
            if (entry.cover_bean?.isJsonObject == true && cover == null) return@mapIndexedNotNull null
            val summary = listOfNotNull(entry.user?.name, "${formatRankCount(entry.work_count.toLong())} 部",
                "${formatRankCount(entry.total_bookmarks)} 收藏")
            return@mapIndexedNotNull RankRow.Series(entry.series_id, entry.title.orEmpty(), summary.joinToString(" · "),
                position, entry.user?.id, query.novel, cover)
        }
        val metric = entry.badge_text?.let(::formatRankBadge)?.takeIf(String::isNotEmpty) ?: when (rank) {
            ShaftRank.VIEW -> "${formatRankCount(entry.view_count)} 浏览"
            ShaftRank.TRENDING -> "热度 ${formatRankCount(entry.score.roundToLong())}"
            else -> "${formatRankCount(entry.bookmark_count)} 收藏"
        }
        val label = "#$position  $metric"
        if (query.novel) entry.bean.novel(query.restrict)?.takeUnless(Novel::isDisabled)?.let { RankRow.Story(it, label) }
        else entry.bean.illust(query.restrict)?.takeUnless(Illust::isDisabled)?.let { RankRow.Illustration(it, label) }
    }
}
