package org.koitharu.kotatsu.parsers.site.ru

import org.json.JSONObject
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.*
import java.text.SimpleDateFormat
import java.util.*

private const val PAGE_SIZE = 20

@MangaSourceParser("WAMANGA", "WaManga", "ru", type = ContentType.MANGA)
internal class WaMangaParser(
	context: MangaLoaderContext,
) : PagedMangaParser(context, MangaParserSource.WAMANGA, PAGE_SIZE) {

	override val configKeyDomain = ConfigKey.Domain("wamanga.ru")

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.ALPHABETICAL)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
		)

	private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
		timeZone = TimeZone.getTimeZone("UTC")
	}

	override suspend fun getFilterOptions() = MangaListFilterOptions()

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		// The API paginates with offset/limit, not page numbers
		val url = buildString {
			append("https://")
			append(domain)
			append("/api/v1/manga?offset=")
			append((page - 1) * pageSize)
			append("&limit=")
			append(pageSize)
			filter.query?.takeIf { it.isNotBlank() }?.let {
				append("&query=")
				append(it.urlEncoded())
			}
		}
		return webClient.httpGet(url).parseJsonArray().mapJSON { parseManga(it) }
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val uuid = manga.url
		val doc = webClient.httpGet("https://$domain/api/v1/manga/$uuid").parseJson()
		val chapters = webClient.httpGet("https://$domain/api/v1/manga/$uuid/chapters").parseJsonArray()
		return manga.copy(
			title = doc.getString("title"),
			altTitles = parseAltTitles(doc),
			rating = RATING_UNKNOWN,
			contentRating = parseContentRating(doc),
			coverUrl = doc.getStringOrNull("coverUrl")?.toAbsoluteUrl(domain) ?: manga.coverUrl,
			largeCoverUrl = doc.getStringOrNull("imageUrl")?.toAbsoluteUrl(domain),
			tags = parseTags(doc),
			state = parseState(doc.getStringOrNull("statusTitle")),
			authors = parseAuthors(doc),
			description = doc.getStringOrNull("description"),
			chapters = chapters.asTypedList<JSONObject>()
				.sortedBy { it.getFloatOrDefault("position", 0f) }
				.mapChapters(reversed = true) { _, chapter -> parseChapter(chapter) },
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val doc = webClient.httpGet("https://$domain/api/v1/chapters/${chapter.url}").parseJson()
		val files = doc.optJSONArray("files") ?: return emptyList()
		return files.asTypedList<JSONObject>()
			.sortedBy { it.getFloatOrDefault("position", 0f) }
			.map { file ->
				val url = file.getString("diskFile").toAbsoluteUrl(domain)
				MangaPage(
					id = generateUid(url),
					url = url,
					preview = null,
					source = source,
				)
			}
	}

	private fun parseManga(doc: JSONObject): Manga {
		val uuid = doc.getString("id")
		val slug = doc.getString("slug")
		val type = doc.getStringOrNull("type") ?: "manga"
		return Manga(
			id = generateUid(uuid),
			url = uuid,
			publicUrl = "https://$domain/$type/$slug",
			title = doc.getString("title"),
			altTitles = parseAltTitles(doc),
			rating = RATING_UNKNOWN,
			contentRating = parseContentRating(doc),
			coverUrl = doc.getStringOrNull("coverUrl")?.toAbsoluteUrl(domain),
			tags = parseTags(doc),
			state = parseState(doc.getStringOrNull("statusTitle")),
			authors = parseAuthors(doc),
			source = source,
		)
	}

	private fun parseChapter(doc: JSONObject): MangaChapter {
		val uuid = doc.getString("id")
		val position = doc.getFloatOrDefault("position", 0f)
		val title = doc.getStringOrNull("title") ?: doc.getStringOrNull("slug")
		return MangaChapter(
			id = generateUid(uuid),
			title = title ?: "Chapter ${position.formatSimple()}",
			number = position,
			volume = 0,
			url = uuid,
			scanlator = null,
			uploadDate = dateFormat.parseSafe(doc.getStringOrNull("createdAt")),
			branch = null,
			source = source,
		)
	}

	private fun parseAltTitles(doc: JSONObject): Set<String> {
		val result = LinkedHashSet<String>()
		doc.optJSONArray("alternateTitles")?.asTypedList<String>()?.filterTo(result) { it.isNotBlank() }
		doc.getStringOrNull("titleEnglish")?.let(result::add)
		return result
	}

	private fun parseTags(doc: JSONObject): Set<MangaTag> {
		val genres = doc.optJSONArray("genres") ?: return emptySet()
		return genres.asTypedList<String>().mapNotNullTo(LinkedHashSet<MangaTag>()) { genre ->
			val name = genre.trim()
			if (name.isEmpty()) {
				null
			} else {
				MangaTag(
					title = name,
					key = name,
					source = source,
				)
			}
		}
	}

	private fun parseAuthors(doc: JSONObject): Set<String> {
		val authors = doc.optJSONArray("authors") ?: return emptySet()
		return authors.asTypedList<String>().filterTo(LinkedHashSet<String>()) { it.isNotBlank() }
	}

	private fun parseState(status: String?): MangaState? = when (status?.lowercase(Locale.ROOT)) {
		"ongoing" -> MangaState.ONGOING
		"completed" -> MangaState.FINISHED
		"paused", "hiatus" -> MangaState.PAUSED
		"abandoned", "dropped" -> MangaState.ABANDONED
		"upcoming", "announce" -> MangaState.UPCOMING
		else -> null
	}

	private fun parseContentRating(doc: JSONObject): ContentRating {
		return if (doc.getBooleanOrDefault("isAdult", false)) ContentRating.ADULT else ContentRating.SAFE
	}
}
