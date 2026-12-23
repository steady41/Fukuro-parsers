package org.koitharu.kotatsu.parsers.site.en

import okhttp3.HttpUrl
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.network.UserAgents
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.getDoubleOrDefault
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.mapJSON
import org.koitharu.kotatsu.parsers.util.json.mapJSONToSet
import org.koitharu.kotatsu.parsers.util.json.toStringSet
import org.koitharu.kotatsu.parsers.util.suspendlazy.suspendLazy
import java.text.SimpleDateFormat
import java.util.*

@MangaSourceParser("ASURASCANS", "AsuraComic", "en")
internal class AsuraScansParser(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.ASURASCANS, pageSize = 30) {

	override val configKeyDomain = ConfigKey.Domain("asurascans.com")

	override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.RATING,
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.NEWEST,
		SortOrder.ALPHABETICAL_DESC,
		SortOrder.ALPHABETICAL,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isAuthorSearchSupported = true,
		)

	private val tags = suspendLazy { fetchTags() }

	private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
		timeZone = TimeZone.getTimeZone("UTC")
	}

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = tags.get(),
		availableStates = EnumSet.of(
			MangaState.ONGOING,
			MangaState.FINISHED,
			MangaState.ABANDONED,
			MangaState.PAUSED,
		),
		availableContentTypes = EnumSet.of(
			ContentType.MANGA,
			ContentType.MANHWA,
			ContentType.MANHUA,
		),
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = urlBuilder()
			.addPathSegment("api")
			.addPathSegment("series")
			.addQueryParameter("limit", pageSize.toString())
			.addQueryParameter("offset", ((page - 1) * pageSize).toString())
			.addQueryParameter("sort", order.toApiSort())
			.addQueryParameter("order", if (order == SortOrder.ALPHABETICAL) "asc" else "desc")
			.apply {
				filter.query?.takeIf { it.isNotBlank() }?.let {
					addQueryParameter("search", it)
				}
				filter.author?.takeIf { it.isNotBlank() }?.let {
					addQueryParameter("author", it)
				}
				if (filter.tags.isNotEmpty()) {
					addQueryParameter("genres", filter.tags.joinToString(separator = ",") { it.key })
				}
				filter.states.oneOrThrowIfMany()?.let {
					addQueryParameter("status", it.toApiStatus())
				}
				filter.types.oneOrThrowIfMany()?.let {
					addQueryParameter("type", it.toApiType())
				}
			}
			.build()
		return webClient.httpGet(url).parseJson()
			.optJSONArray("data")
			?.mapJSON { it.toManga() }
			.orEmpty()
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val seriesSlug = manga.url.toSeriesSlug()
		val details = webClient.httpGet(apiUrl("series", seriesSlug)).parseJson()
			.getJSONObject("series")
		val chapters = webClient.httpGet(apiUrl("series", seriesSlug, "chapters")).parseJson()
			.optJSONArray("data")
		return manga.copy(
			title = details.getString("title"),
			altTitles = details.optJSONArray("alt_titles")?.toStringSet().orEmpty(),
			description = details.getStringOrNull("description"),
			coverUrl = details.getStringOrNull("cover") ?: manga.coverUrl,
			largeCoverUrl = details.getStringOrNull("banner"),
			rating = details.getDoubleOrDefault("rating", 0.0).toRating(),
			tags = details.genresToTags(),
			authors = setOfNotNull(details.getStringOrNull("author")),
			state = details.getStringOrNull("status").toMangaState(),
			publicUrl = "/comics/$seriesSlug".toAbsoluteUrl(domain),
			chapters = chapters?.mapChapters(reversed = true) { _, jo ->
				jo.toChapter(seriesSlug)
			} ?: emptyList(),
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val (seriesSlug, chapterSlug) = chapter.url.toChapterPath()
		val pages = webClient.httpGet(apiUrl("series", seriesSlug, "chapters", chapterSlug))
			.parseJson()
			.getJSONObject("data")
			.getJSONObject("chapter")
			.optJSONArray("pages")
			?: return emptyList()
		return pages.mapJSON { jo ->
			val url = jo.getString("url")
			MangaPage(
				id = generateUid(url),
				url = url,
				preview = null,
				source = source,
			)
		}
	}

	private suspend fun fetchTags(): Set<MangaTag> {
		return webClient.httpGet(apiUrl("genres")).parseJson()
			.optJSONArray("data")
			?.mapJSONToSet { jo ->
				MangaTag(
					key = jo.getString("slug"),
					title = jo.getString("name"),
					source = source,
				)
			}
			.orEmpty()
	}

	private fun JSONObject.toManga(): Manga {
		val slug = getString("slug")
		val url = "/comics/$slug"
		return Manga(
			id = generateUid(url),
			title = getString("title"),
			altTitles = optJSONArray("alt_titles")?.toStringSet().orEmpty(),
			url = url,
			publicUrl = url.toAbsoluteUrl(domain),
			coverUrl = getStringOrNull("cover"),
			rating = getDoubleOrDefault("rating", 0.0).toRating(),
			tags = genresToTags(),
			state = getStringOrNull("status").toMangaState(),
			authors = emptySet(),
			source = source,
			contentRating = if (isNsfwSource) ContentRating.ADULT else null,
		)
	}

	private fun JSONObject.genresToTags(): Set<MangaTag> {
		val array = optJSONArray("genres") ?: return emptySet()
		return array.mapJSONToSet { jo ->
			MangaTag(
				key = jo.getString("slug"),
				title = jo.getString("name"),
				source = source,
			)
		}
	}

	private fun JSONObject.toChapter(seriesSlug: String): MangaChapter {
		val chapterSlug = getString("slug")
		val url = "/comics/$seriesSlug/chapter/$chapterSlug"
		return MangaChapter(
			id = generateUid(url),
			title = getStringOrNull("title"),
			number = getDoubleOrDefault("number", 0.0).toFloat(),
			volume = 0,
			url = url,
			scanlator = null,
			uploadDate = parseDate(getStringOrNull("published_at")),
			branch = null,
			source = source,
		)
	}

	private fun parseDate(value: String?): Long {
		val cleaned = value?.substringBefore('.')?.removeSuffix("Z") ?: return 0L
		return dateFormat.parseSafe(cleaned)
	}

	private fun Double.toRating(): Float = if (this > 0.0) {
		(this / 10.0).toFloat().coerceIn(0f, 1f)
	} else {
		RATING_UNKNOWN
	}

	private fun MangaState.toApiStatus(): String = when (this) {
		MangaState.ONGOING -> "ongoing"
		MangaState.FINISHED -> "completed"
		MangaState.PAUSED -> "hiatus"
		MangaState.ABANDONED -> "dropped"
		else -> throw IllegalArgumentException("$this not supported")
	}

	private fun String?.toMangaState(): MangaState? = when (this) {
		"ongoing" -> MangaState.ONGOING
		"completed" -> MangaState.FINISHED
		"hiatus" -> MangaState.PAUSED
		"dropped", "axed" -> MangaState.ABANDONED
		"upcoming" -> MangaState.UPCOMING
		else -> null
	}

	private fun ContentType.toApiType(): String = when (this) {
		ContentType.MANGA -> "manga"
		ContentType.MANHWA -> "manhwa"
		ContentType.MANHUA -> "manhua"
		else -> throw IllegalArgumentException("$this not supported")
	}

	private fun SortOrder.toApiSort(): String = when (this) {
		SortOrder.RATING -> "rating"
		SortOrder.UPDATED -> "latest"
		SortOrder.POPULARITY -> "popular"
		SortOrder.NEWEST -> "newest"
		SortOrder.ALPHABETICAL, SortOrder.ALPHABETICAL_DESC -> "title"
		else -> "latest"
	}

	private fun String.toSeriesSlug(): String {
		val slug = substringAfter("/comics/").substringBefore('/').substringBefore('?')
		return slug.replace(SERIES_URL_TOKEN_REGEX, "$1")
	}

	private fun String.toChapterPath(): Pair<String, String> {
		val match = CHAPTER_URL_REGEX.find(this)
			?: throw IllegalArgumentException("Invalid chapter url: $this")
		return match.groupValues[1] to match.groupValues[2]
	}

	private fun apiUrl(vararg segments: String): HttpUrl = urlBuilder()
		.addPathSegment("api")
		.apply { segments.forEach { addPathSegment(it) } }
		.build()

	private companion object {

		private val SERIES_URL_TOKEN_REGEX = Regex("""^(.*)-[0-9a-f]{8}$""")

		private val CHAPTER_URL_REGEX = Regex("""/comics/([^/?#]+)/chapter/([^/?#]+)""")
	}
}
