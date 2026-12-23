package org.koitharu.kotatsu.parsers.site.id

import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterCapabilities
import org.koitharu.kotatsu.parsers.model.MangaListFilterOptions
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.RATING_UNKNOWN
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.util.generateUid
import org.koitharu.kotatsu.parsers.util.json.getBooleanOrDefault
import org.koitharu.kotatsu.parsers.util.json.getDoubleOrDefault
import org.koitharu.kotatsu.parsers.util.json.getIntOrDefault
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.mapJSON
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNullToSet
import org.koitharu.kotatsu.parsers.util.json.mapJSONToSet
import org.koitharu.kotatsu.parsers.util.mapChapters
import org.koitharu.kotatsu.parsers.util.parseJson
import org.koitharu.kotatsu.parsers.util.parseSafe
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl
import org.koitharu.kotatsu.parsers.util.urlBuilder
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone

@MangaSourceParser("IKIRU", "Ikiru", "id")
internal class Ikiru(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.IKIRU, 24) {

	override val configKeyDomain = ConfigKey.Domain("v1.ikiru.ws")

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.RATING,
		SortOrder.ALPHABETICAL,
		SortOrder.NEWEST,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isAuthorSearchSupported = true,
		)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = fetchAvailableTags(),
		availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED, MangaState.PAUSED),
		availableContentTypes = EnumSet.of(
			ContentType.MANGA,
			ContentType.MANHWA,
			ContentType.MANHUA,
			ContentType.NOVEL,
		),
	)

	private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
		timeZone = TimeZone.getTimeZone("UTC")
	}

	private val generatedChapterTitle = Regex(""".*\bChapter\s+[\d.]+\s*$""", RegexOption.IGNORE_CASE)

	override suspend fun getListPage(
		page: Int,
		order: SortOrder,
		filter: MangaListFilter,
	): List<Manga> {
		val url = apiUrl("series")
			.addQueryParameter("page", page.toString())
			.addQueryParameter("limit", pageSize.toString())
			.addQueryParameter("sort", order.toSortParameter())

		filter.query?.let {
			url.addQueryParameter("q", it)
		}
		filter.tags.takeIf { it.isNotEmpty() }?.let { tags ->
			url.addQueryParameter("genre", tags.joinToString(",") { it.key })
		}
		filter.tagsExclude.takeIf { it.isNotEmpty() }?.let { tags ->
			url.addQueryParameter("exclude", tags.joinToString(",") { it.key })
		}
		filter.states.firstOrNull()?.toStatusParameter()?.let {
			url.addQueryParameter("status", it)
		}
		filter.types.firstOrNull()?.toTypeParameter()?.let {
			url.addQueryParameter("type", it)
		}
		filter.author?.takeIf { it.isNotEmpty() }?.let {
			url.addQueryParameter("author", it)
		}

		val json = webClient.httpGet(url.build()).parseJson()
		return json.getJSONArray("data").mapJSON { it.toManga() }
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = manga.url.substringAfterLast('/')
		val json = webClient.httpGet(apiUrl("series", slug).build()).parseJson()
		val jo = json.getJSONObject("data")
		return manga.copy(
			title = jo.getString("title"),
			altTitles = jo.optJSONArray("altTitles").toStringSet(),
			description = jo.getStringOrNull("synopsis"),
			coverUrl = jo.getStringOrNull("coverUrl") ?: manga.coverUrl,
			rating = jo.parseRating(),
			contentRating = if (jo.getBooleanOrDefault("isAdult", false)) {
				ContentRating.ADULT
			} else {
				manga.contentRating
			},
			tags = jo.parseTags(),
			state = jo.parseState() ?: manga.state,
			authors = setOfNotNull(jo.getStringOrNull("author")),
			chapters = jo.optJSONArray("chapters")?.mapChapters(reversed = true) { _, chapter ->
				chapter.toChapter(slug)
			},
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val path = chapter.url.substringAfter("/series/", "")
		val slug = path.substringBefore("/chapter/")
		val number = path.substringAfter("/chapter/", "")
		if (slug.isEmpty() || number.isEmpty()) return emptyList()
		val json = webClient.httpGet(apiUrl("series", slug, "chapters", number).build()).parseJson()
		val pages = json.getJSONObject("data").optJSONArray("pages") ?: return emptyList()
		return pages.mapJSON { jo ->
			val imageUrl = jo.getString("imageUrl")
			MangaPage(
				id = generateUid(imageUrl),
				url = imageUrl,
				preview = null,
				source = source,
			)
		}
	}

	private fun JSONObject.toManga(): Manga {
		val slug = getString("slug")
		val url = "/series/$slug"
		return Manga(
			id = generateUid(url),
			url = url,
			publicUrl = url.toAbsoluteUrl(domain),
			title = getString("title"),
			altTitles = optJSONArray("altTitles").toStringSet(),
			coverUrl = getStringOrNull("coverUrl"),
			rating = parseRating(),
			contentRating = if (getBooleanOrDefault("isAdult", false)) ContentRating.ADULT else null,
			tags = parseTags(),
			state = parseState(),
			authors = setOfNotNull(getStringOrNull("author")),
			source = source,
		)
	}

	private fun JSONObject.toChapter(slug: String): MangaChapter? {
		val numberString = opt("chapterNumber")?.toString() ?: return null
		val number = numberString.toFloatOrNull() ?: return null
		val url = "/series/$slug/chapter/$numberString"
		return MangaChapter(
			id = generateUid(url),
			title = getStringOrNull("title")?.takeUnless { generatedChapterTitle.matches(it) },
			number = number,
			volume = 0,
			url = url,
			scanlator = null,
			uploadDate = parseDate(getStringOrNull("publishedAt")),
			branch = null,
			source = source,
		)
	}

	private fun JSONObject.parseTags(): Set<MangaTag> {
		val genres = optJSONArray("genreObjects") ?: optJSONArray("genreList") ?: return emptySet()
		return genres.mapJSONToSet { jo ->
			MangaTag(
				key = jo.getString("slug"),
				title = jo.getString("name"),
				source = source,
			)
		}
	}

	private fun JSONObject.parseState(): MangaState? = when (getStringOrNull("status")?.lowercase(Locale.ROOT)) {
		"ongoing" -> MangaState.ONGOING
		"completed", "complete", "finished" -> MangaState.FINISHED
		"hiatus", "on hiatus", "paused" -> MangaState.PAUSED
		else -> null
	}

	private fun JSONObject.parseRating(): Float {
		val rating = getDoubleOrDefault("rating", 0.0).toFloat()
		return if (rating > 0f) (rating / 10f).coerceIn(0f, 1f) else RATING_UNKNOWN
	}

	private fun parseDate(date: String?): Long {
		if (date.isNullOrEmpty()) return 0L
		return dateFormat.parseSafe(date.substringBefore('.').removeSuffix("Z"))
	}

	private fun JSONArray?.toStringSet(): Set<String> {
		val array = this ?: return emptySet()
		return buildSet(array.length()) {
			for (i in 0 until array.length()) {
				array.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
			}
		}
	}

	private fun SortOrder.toSortParameter(): String = when (this) {
		SortOrder.UPDATED, SortOrder.UPDATED_ASC -> "update"
		SortOrder.RATING, SortOrder.RATING_ASC -> "rating"
		SortOrder.ALPHABETICAL, SortOrder.ALPHABETICAL_DESC -> "title"
		SortOrder.NEWEST, SortOrder.NEWEST_ASC, SortOrder.ADDED, SortOrder.ADDED_ASC -> "added"
		else -> "popular"
	}

	private fun MangaState.toStatusParameter(): String? = when (this) {
		MangaState.ONGOING -> "Ongoing"
		MangaState.FINISHED -> "Completed"
		MangaState.PAUSED -> "Hiatus"
		else -> null
	}

	private fun ContentType.toTypeParameter(): String? = when (this) {
		ContentType.MANGA -> "Manga"
		ContentType.MANHWA -> "Manhwa"
		ContentType.MANHUA -> "Manhua"
		ContentType.NOVEL -> "Novel"
		else -> null
	}

	private suspend fun fetchAvailableTags(): Set<MangaTag> {
		val json = webClient.httpGet(apiUrl("genres").build()).parseJson()
		return json.getJSONArray("data").mapJSONNotNullToSet { jo ->
			if (jo.getIntOrDefault("seriesCount", 0) <= 0) return@mapJSONNotNullToSet null
			MangaTag(
				key = jo.getString("slug"),
				title = jo.getString("name"),
				source = source,
			)
		}
	}

	private fun apiUrl(vararg path: String): HttpUrl.Builder {
		val builder = urlBuilder()
			.addPathSegment("api")
			.addPathSegment("v1")
		path.forEach { builder.addPathSegment(it) }
		return builder
	}
}
