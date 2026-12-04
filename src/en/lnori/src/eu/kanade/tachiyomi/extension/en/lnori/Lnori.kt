package eu.kanade.tachiyomi.novelextension.en.lnori

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.NovelSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.utils.SlugPath
import keiyoushi.utils.getPreferences
import keiyoushi.utils.jsonInstance
import keiyoushi.utils.parseAs
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import uy.kohesive.injekt.api.get

@Source
abstract class Lnori :
    KeiSource(),
    NovelSource,
    ConfigurableSource {

    override val supportsLatest = true

    /**
     * The site's novel detail URL shape, as `/series/<id>/<slug>`. [SManga.url] is stored as the
     * bare (possibly multi-segment) remainder via [mangaPathTemplate]; a stored value starting
     * with "/" is a pre-existing full-path entry and is resolved unchanged.
     */
    private val mangaPathTemplate = SlugPath("/series/")

    private val preferences: SharedPreferences by lazy {
        getPreferences()
    }

    private var cachedNovels: List<NovelData>? = null
    private var cacheTimestamp: Long = 0
    private val cacheLifetime = DAY_MILLIS

    @Serializable
    class NovelData(
        val id: String,
        val title: String,
        val author: String,
        val tags: List<String>,
        val rel: Int,
        val date: String,
        val volumes: Int,
        val url: String,
        val coverUrl: String,
        val description: String,
    )

    // ======================== Helper: Resolve Image URL ========================

    /** First usable image source on this element (srcset > data-src > src), or null. */
    private fun Element.imageUrl(): String? = attr("srcset").split(",").firstOrNull()?.trim()?.split(" ")?.firstOrNull()?.takeIf { it.isNotEmpty() }
        ?: attr("data-src").ifEmpty { null }
        ?: attr("src").ifEmpty { null }

    private fun resolveImageUrl(url: String): String = when {
        url.isBlank() -> ""
        url.startsWith("http") -> url
        url.startsWith("//") -> "https:$url"
        url.startsWith("/") -> "$baseUrl$url"
        else -> "$baseUrl/$url"
    }

    // ======================== Load All Data ========================

    private suspend fun loadAllNovels(): List<NovelData> {
        val currentTime = System.currentTimeMillis()
        if (cachedNovels != null && currentTime - cacheTimestamp < cacheLifetime) {
            updateFilterCache(cachedNovels!!)
            return cachedNovels!!
        }

        loadCachedNovels()?.let { cached ->
            if (currentTime - loadCachedNovelsTimestamp() < cacheLifetime) {
                cachedNovels = cached
                cacheTimestamp = loadCachedNovelsTimestamp()
                updateFilterCache(cached)
                return cached
            }
        }

        val novels = try {
            // Lnori exposes the entire series catalog at /library — fetch that page
            val response = client.get("$baseUrl/library", headers, Fetch.DOCUMENT)
            // NOTE: the raw html string is also needed below (parseFromJsonScript regex-matches
            // over it), so the body can only be read once here - response.asJsoup() would
            // consume it a second time and throw, so parse the already-read string instead.
            val html = response.body.string()
            val document = Jsoup.parse(html, response.request.url.toString())

            // Primary parsing: article.card elements with data-* attributes
            parseFromLibrary(document)
                .ifEmpty { parseFromJsonScript(html, document) }
                .ifEmpty { parseFromArticleElements(document) }
                .ifEmpty { parseFromLinksAndTitles(document) }
                .also {
                    if (it.isNotEmpty()) {
                        saveCachedNovels(it, currentTime)
                    }
                }
        } catch (_: Exception) {
            cachedNovels ?: loadCachedNovels().orEmpty()
        }

        // Update cached filters (tags, authors) from results
        try {
            updateFilterCache(novels)
        } catch (_: Exception) {}

        cachedNovels = novels
        cacheTimestamp = currentTime
        return novels
    }

    /** Try to extract novels from embedded JSON (__NEXT_DATA__ or similar window.* scripts) */
    private fun parseFromJsonScript(html: String, document: Document): List<NovelData> {
        val novels = mutableListOf<NovelData>()

        // Try __NEXT_DATA__ (Next.js)
        val nextDataScript = document.selectFirst("script#__NEXT_DATA__")
        if (nextDataScript != null) {
            try {
                val root = jsonInstance.parseToJsonElement(nextDataScript.html()).jsonObject
                // Walk down props.pageProps to find an array of novels
                val pageProps = root["props"]?.jsonObject?.get("pageProps")?.jsonObject
                // Try common keys
                for (key in listOf("novels", "books", "series", "items", "data", "posts")) {
                    val arr = pageProps?.get(key)?.jsonArray
                    if (arr != null && arr.isNotEmpty()) {
                        arr.forEach { elem ->
                            parseJsonNovelItem(elem.jsonObject)?.let { novels.add(it) }
                        }
                        if (novels.isNotEmpty()) return novels
                    }
                }
                // Deep search for any array with slug/title fields
                val found = findNovelArrayInJson(root)
                if (found.isNotEmpty()) return found
            } catch (_: Exception) {}
        }

        // Try window.__DATA__ = {...}  or  window.__NOVELS__ = [...]
        val scriptBodies = document.select("script:not([src])").map { it.html() }
        for (scriptBody in scriptBodies) {
            val jsonMatch = Regex("""window\.__(?:DATA|NOVELS|BOOKS|SERIES|APP_DATA)__\s*=\s*(\{[\s\S]*?\});?\s*\n""")
                .find(scriptBody)
                ?: Regex("""window\.__(?:DATA|NOVELS|BOOKS|SERIES|APP_DATA)__\s*=\s*(\[[\s\S]*?\]);?\s*\n""")
                    .find(scriptBody)
            if (jsonMatch != null) {
                try {
                    val root = jsonInstance.parseToJsonElement(jsonMatch.groupValues[1])
                    val found = findNovelArrayInJson(root)
                    if (found.isNotEmpty()) return found
                } catch (_: Exception) {}
            }

            // Try JSON-LD with @type Book/CreativeWorkSeries
            if (scriptBody.contains("\"@type\"") && (scriptBody.contains("Book") || scriptBody.contains("Novel"))) {
                try {
                    val root = jsonInstance.parseToJsonElement(scriptBody.trim())
                    val arr = when {
                        root.jsonObject.containsKey("@graph") -> root.jsonObject["@graph"]!!.jsonArray
                        root is JsonArray -> root.jsonArray
                        else -> null
                    }
                    arr?.forEach { elem ->
                        parseJsonLdItem(elem.jsonObject)?.let { novels.add(it) }
                    }
                } catch (_: Exception) {}
            }
        }

        return novels
    }

    private fun findNovelArrayInJson(element: JsonElement): List<NovelData> {
        val novels = mutableListOf<NovelData>()
        try {
            when {
                element is JsonArray -> {
                    if (element.size > 0) {
                        val first = element[0].jsonObject
                        if (first.containsKey("title") || first.containsKey("slug") || first.containsKey("name")) {
                            element.forEach { parseJsonNovelItem(it.jsonObject)?.let { n -> novels.add(n) } }
                            if (novels.isNotEmpty()) return novels
                        }
                    }
                    // recurse
                    for (e in element) {
                        val found = findNovelArrayInJson(e)
                        if (found.isNotEmpty()) return found
                    }
                }

                element is JsonObject -> {
                    for ((_, v) in element) {
                        val found = findNovelArrayInJson(v)
                        if (found.isNotEmpty()) return found
                    }
                }

                else -> {}
            }
        } catch (_: Exception) {}
        return novels
    }

    private fun parseJsonNovelItem(obj: JsonObject): NovelData? {
        val id = obj["id"]?.jsonPrimitive?.contentOrNull
            ?: obj["slug"]?.jsonPrimitive?.contentOrNull
            ?: return null
        val title = obj["title"]?.jsonPrimitive?.contentOrNull
            ?: obj["name"]?.jsonPrimitive?.contentOrNull
            ?: return null
        val author = obj["author"]?.jsonPrimitive?.contentOrNull ?: ""
        val tagsRaw = try {
            obj["tags"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        val slug = obj["slug"]?.jsonPrimitive?.contentOrNull ?: id
        val cover = obj["coverImage"]?.jsonPrimitive?.contentOrNull
            ?: obj["cover"]?.jsonPrimitive?.contentOrNull ?: ""
        val volumes = obj["volumeCount"]?.jsonPrimitive?.intOrNull
            ?: obj["volumes"]?.jsonPrimitive?.intOrNull ?: 1
        val date = obj["updatedAt"]?.jsonPrimitive?.contentOrNull
            ?: obj["publishedAt"]?.jsonPrimitive?.contentOrNull ?: ""
        val desc = obj["description"]?.jsonPrimitive?.contentOrNull ?: ""
        return NovelData(
            id = id, title = title, author = author, tags = tagsRaw,
            rel = 0, date = date, volumes = volumes,
            url = "/$slug/", coverUrl = resolveImageUrl(cover), description = desc,
        )
    }

    private fun parseJsonLdItem(obj: JsonObject): NovelData? {
        val type = obj["@type"]?.jsonPrimitive?.contentOrNull ?: return null
        if (!type.contains("Book") && !type.contains("Novel") && !type.contains("Series")) return null
        val title = obj["name"]?.jsonPrimitive?.contentOrNull ?: return null
        val url = obj["url"]?.jsonPrimitive?.contentOrNull ?: return null
        val author = try {
            obj["author"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull ?: ""
        } catch (_: Exception) {
            ""
        }
        val cover = try {
            obj["image"]?.jsonPrimitive?.contentOrNull ?: ""
        } catch (_: Exception) {
            ""
        }
        val desc = obj["description"]?.jsonPrimitive?.contentOrNull ?: ""
        val slug = url.trimEnd('/').substringAfterLast('/')
        return NovelData(
            id = slug, title = title, author = author, tags = emptyList(),
            rel = 0, date = "", volumes = 1,
            url = url.removePrefix(baseUrl).ifEmpty { "/$slug/" },
            coverUrl = resolveImageUrl(cover), description = desc,
        )
    }

    /** Try article elements with data-* attributes or generic article/card structure */
    private fun parseFromArticleElements(document: Document): List<NovelData> {
        // Prefer elements with data-id; fall back to any article
        val cards = document.select("[data-id]").ifEmpty {
            document.select("article, .card, .book-item, .novel-item, li.item")
        }
        return cards.mapNotNull { card ->
            // ID: prefer data-id, otherwise derive from URL
            val dataId = card.attr("data-id")
            val link = card.selectFirst("a[href]")
            val href = link?.attr("href") ?: ""

            val id = dataId.ifEmpty {
                // derive from href: /series/3336/slug ? "3336-slug" or last path segment
                href.trimEnd('/').split("/").filter { it.isNotEmpty() }.takeLast(2)
                    .joinToString("-").ifEmpty { return@mapNotNull null }
            }

            val title = card.attr("data-t").ifEmpty {
                card.selectFirst("h3, h2, h4, [class*=title], [class*=name]")?.text()
                    ?: link?.text()?.takeIf { it.length > 2 }
                    ?: return@mapNotNull null
            }

            val author = card.attr("data-a").ifEmpty {
                card.selectFirst("[class*=author], .author")?.text() ?: ""
            }
            val tagsRaw = card.attr("data-tags").ifEmpty { card.attr("data-tag") }
            val tags = tagsRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            val rel = card.attr("data-rel").toIntOrNull() ?: 0
            val date = card.attr("data-d").ifEmpty { card.attr("data-date") }
            val volumes = card.attr("data-v").toIntOrNull() ?: 1
            val cardUrl = href.ifEmpty { "/$id/" }
            val imgEl = card.selectFirst("img")
            val cover = imgEl?.let { img ->
                img.attr("data-src").ifEmpty { null }
                    ?: img.attr("srcset").split(",").firstOrNull()?.trim()?.split(" ")?.firstOrNull()?.takeIf { it.isNotEmpty() }
                    ?: img.attr("src").ifEmpty { null }
            }?.let { resolveImageUrl(it) } ?: ""
            NovelData(
                id = id, title = title, author = author, tags = tags,
                rel = rel, date = date, volumes = volumes,
                url = if (cardUrl.startsWith("/")) cardUrl else "/$cardUrl",
                coverUrl = cover,
                description = card.selectFirst("[class*=desc], [class*=synopsis]")?.text() ?: "",
            )
        }
    }

    /** Last resort: extract from any card-like links with titles */
    private fun parseFromLinksAndTitles(document: Document): List<NovelData> {
        return document.select("article a[href], .card a[href], .book-item a[href], a[href*='/series/']")
            .distinctBy { it.attr("href") }
            .mapNotNull { link ->
                val href = link.attr("href").takeIf { it.contains("/") } ?: return@mapNotNull null
                val title = link.selectFirst("h3, h2, h4, [class*=title]")?.text()
                    ?: link.attr("title").trim().takeIf { it.length > 2 }
                    ?: link.text().takeIf { it.length > 3 }
                    ?: return@mapNotNull null
                // Extract ID from href: /series/3336/slug ? "3336-slug"
                val pathParts = href.trimEnd('/').split("/").filter { it.isNotEmpty() }
                val slug = pathParts.takeLast(2).joinToString("-").ifEmpty { href.trimEnd('/').substringAfterLast('/') }
                val img = link.selectFirst("img")
                val cover = img?.attr("src")?.ifEmpty { img.attr("data-src") }?.let { resolveImageUrl(it) } ?: ""
                NovelData(
                    id = slug, title = title, author = "", tags = emptyList(),
                    rel = 0, date = "", volumes = 1,
                    url = if (href.startsWith("/")) href else "/$href",
                    coverUrl = cover, description = "",
                )
            }
    }

    private fun novelDataToSManga(novel: NovelData): SManga = SManga.create().apply {
        val relativeUrl = novel.url.let {
            when {
                it.startsWith("http") -> it.removePrefix(baseUrl)
                it.startsWith("/") -> it
                else -> "/$it"
            }
        }
        url = mangaPathTemplate.slug(relativeUrl)
        title = novel.title
        thumbnail_url = novel.coverUrl
        author = novel.author
        genre = novel.tags.joinToString()
        description = novel.description
    }

    // ======================== Popular ========================

    override suspend fun getPopularManga(page: Int): MangasPage {
        val novels = loadAllNovels()
        val sorted = novels.sortedByDescending { it.rel }
        val mangas = sorted.map { novelDataToSManga(it) }
        return MangasPage(mangas, false)
    }

    // ======================== Latest ========================

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        val novels = loadAllNovels()
        val sorted = novels.sortedByDescending { it.date }
        val mangas = sorted.map { novelDataToSManga(it) }
        return MangasPage(mangas, false)
    }

    // ======================== Search ========================

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        var novels = loadAllNovels()

        novels = LnoriSearch.filter(query, novels) {
            LnoriSearch.Fields(it.title, it.author, it.tags, it.description)
        }

        filters.forEach { filter ->
            when (filter) {
                is TagFilter -> {
                    // Collect include/exclude lists from tri-state tags
                    val includes = filter.state.filterIsInstance<TagTriState>().filter { it.state == Filter.TriState.STATE_INCLUDE }.map { it.name.lowercase() }
                    val excludes = filter.state.filterIsInstance<TagTriState>().filter { it.state == Filter.TriState.STATE_EXCLUDE }.map { it.name.lowercase() }

                    if (includes.isNotEmpty()) {
                        novels = novels.filter { novel ->
                            val novelTags = novel.tags.map { it.lowercase() }
                            includes.all { inc -> novelTags.any { it.contains(inc) } }
                        }
                    }

                    if (excludes.isNotEmpty()) {
                        novels = novels.filter { novel ->
                            val novelTags = novel.tags.map { it.lowercase() }
                            excludes.none { ex -> novelTags.any { it.contains(ex) } }
                        }
                    }
                }

                is AuthorSelect -> {
                    val idx = filter.state
                    if (idx != null && idx > 0) {
                        val author = filter.values[idx]
                        novels = novels.filter { it.author.equals(author, ignoreCase = true) }
                    }
                }

                is Filter.Text -> {
                    // Keep text inputs as quick alternatives. We look for the author text field specifically.
                    if (filter.name == "Author (text)" && filter.state.isNotBlank()) {
                        val authorQuery = filter.state.lowercase()
                        novels = novels.filter { it.author.lowercase().contains(authorQuery) || it.title.lowercase().contains(authorQuery) }
                    }

                    if (filter.name == "Minimum Volumes" && filter.state.isNotBlank()) {
                        val minVols = filter.state.toIntOrNull() ?: 0
                        novels = novels.filter { it.volumes >= minVols }
                    }
                }

                is SortFilter -> {
                    novels = when (filter.state) {
                        0 -> novels.sortedByDescending { it.rel }
                        1 -> novels.sortedByDescending { it.date }
                        2 -> novels.sortedBy { it.date }
                        3 -> novels.sortedBy { it.title }
                        4 -> novels.sortedByDescending { it.title }
                        5 -> novels.sortedByDescending { it.volumes }
                        else -> novels
                    }
                }

                else -> {}
            }
        }

        return MangasPage(novels.map { novelDataToSManga(it) }, false)
    }

    // ======================== Details ========================

    private fun buildMangaDetailsUrl(manga: SManga): String = mangaPathTemplate.absolute(baseUrl, manga.url)

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        // Details and the volume list both live in the series page's JSON-LD - fetch it once.
        val series = fetchSeries(buildMangaDetailsUrl(manga))

        val updatedManga = if (fetchDetails) series.toSManga() else manga
        val updatedChapters = if (fetchChapters) fetchChapterList(series, chapters) else chapters

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private suspend fun fetchSeries(url: String): SeriesDto = client.get(url, headers, Fetch.DOCUMENT).asJsoup().parseSeries()

    private fun Document.parseSeries(): SeriesDto = selectFirst("script[type=application/ld+json]")!!.data().parseAs()

    override fun getMangaUrl(manga: SManga): String = mangaPathTemplate.absolute(baseUrl, manga.url)

    // SManga.url is a bare slug, so the stock baseUrl + manga.url (used by apps for related titles) loses its "/".
    override fun mangaDetailsRequest(manga: SManga): Request = GET(getMangaUrl(manga), headers)

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val manga = SManga.create().apply { this.url = mangaPathTemplate.slug(url.encodedPath) }
        val response = client.get(buildMangaDetailsUrl(manga), headers, Fetch.DOCUMENT, ensureSuccess = false)
        if (!response.isSuccessful) return null
        return response.asJsoup().parseSeries().toSManga().apply { this.url = manga.url }
    }

    /** Parse the Lnori /library page which contains all series as <article class="card"> */
    private fun parseFromLibrary(document: Document): List<NovelData> {
        val cards = document.select("article.card")
        return cards.mapNotNull { card ->
            val id = card.attr("data-id").ifEmpty { return@mapNotNull null }

            val title = card.attr("data-t").ifEmpty {
                card.selectFirst(".card-title span, .card-title, .card-title a")?.text()
                    ?: return@mapNotNull null
            }

            val author = card.attr("data-a").ifEmpty {
                card.selectFirst(".popup-author, .author")?.text()?.split("(")?.firstOrNull() ?: ""
            }

            val year = card.attr("data-d").ifEmpty { card.selectFirst(".card-meta .year-badge")?.text() ?: "" }

            val volumes = card.attr("data-v").toIntOrNull()
                ?: card.selectFirst(".card-meta span")?.text()?.filter { it.isDigit() }?.toIntOrNull()
                ?: 1

            val tags = card.attr("data-tags").ifEmpty {
                card.select(".popup-tag").map { it.text() }.joinToString(",")
            }
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            val rel = card.attr("data-rel").toIntOrNull() ?: 0

            val href = card.selectFirst(".stretched-link, .card-cover a, .card-title a")?.attr("href")
                ?: "/series/$id/"

            val cover = listOf(".card-cover img", "img").firstNotNullOfOrNull { selector ->
                card.select(selector).firstNotNullOfOrNull { it.imageUrl() }
            } ?: ""

            val desc = card.selectFirst(".popup-description")?.text() ?: ""

            NovelData(
                id = id,
                title = title,
                author = author,
                tags = tags,
                rel = rel,
                date = year,
                volumes = volumes,
                url = if (href.startsWith("http")) {
                    href.removePrefix(baseUrl)
                } else if (href.startsWith("/")) {
                    href
                } else {
                    "/$href"
                },
                coverUrl = resolveImageUrl(cover),
                description = desc,
            )
        }
    }

    private fun updateFilterCache(novels: List<NovelData>) {
        val allTags = novels.flatMap { it.tags }.map { it.trim() }.filter { it.isNotEmpty() }.map { it.lowercase() }.distinct().sorted()
        val allAuthors = novels.map { it.author.trim() }.filter { it.isNotEmpty() }.distinct().sorted()

        val cachedTags = loadCachedTags()
        val cachedAuthors = loadCachedAuthors()

        if (allTags != cachedTags || allAuthors != cachedAuthors) {
            try {
                preferences.edit()
                    .putString(FILTERS_TAGS_KEY, jsonInstance.encodeToString(allTags))
                    .putString(FILTERS_AUTHORS_KEY, jsonInstance.encodeToString(allAuthors))
                    .putLong(FILTERS_CACHE_TIME_KEY, System.currentTimeMillis())
                    .apply()
            } catch (_: Exception) {}
        }
    }

    private fun loadCachedNovels(): List<NovelData>? {
        val raw = preferences.getString(LIBRARY_CACHE_KEY, null) ?: return null
        return try {
            jsonInstance.decodeFromString(raw)
        } catch (_: Exception) {
            null
        }
    }

    private fun loadCachedNovelsTimestamp(): Long = preferences.getLong(LIBRARY_CACHE_TIME_KEY, 0L)

    private fun saveCachedNovels(novels: List<NovelData>, timestamp: Long) {
        try {
            preferences.edit()
                .putString(LIBRARY_CACHE_KEY, jsonInstance.encodeToString(novels))
                .putLong(LIBRARY_CACHE_TIME_KEY, timestamp)
                .apply()
        } catch (_: Exception) {}
    }

    private fun clearLibraryCache() {
        try {
            preferences.edit()
                .remove(LIBRARY_CACHE_KEY)
                .remove(LIBRARY_CACHE_TIME_KEY)
                .remove(FILTERS_TAGS_KEY)
                .remove(FILTERS_AUTHORS_KEY)
                .remove(FILTERS_CACHE_TIME_KEY)
                .apply()
        } catch (_: Exception) {}
        cachedNovels = null
        cacheTimestamp = 0
    }

    private fun loadCachedTags(): List<String> {
        val raw = preferences.getString(FILTERS_TAGS_KEY, null) ?: return emptyList()
        return try {
            jsonInstance.decodeFromString(raw)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun loadCachedAuthors(): List<String> {
        val raw = preferences.getString(FILTERS_AUTHORS_KEY, null) ?: return emptyList()
        return try {
            jsonInstance.decodeFromString(raw)
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ======================== Chapters ========================

    /**
     * One chapter per TOC entry of every volume, newest first. A volume's TOC is only on its book
     * page (up to ~700 KB), so volumes whose split chapters are already stored with matching numbers
     * are kept as they are instead of being fetched again on every library update.
     */
    private suspend fun fetchChapterList(series: SeriesDto, existing: List<SChapter>): List<SChapter> {
        val volumes = LnoriChapters.volumes(series.hasPart)
        val bases = LnoriChapters.volumeBases(volumes)
        val existingByPath = existing.groupBy { it.url.substringBefore('#') }
        val fetchPermits = Semaphore(2)

        return coroutineScope {
            volumes.zip(bases).map { (volume, base) ->
                async {
                    existingByPath[volume.path]
                        ?.takeIf { stored -> stored.any { '#' in it.url } && stored.all { LnoriChapters.isPartOf(it.chapter_number, base) } }
                        ?.sortedBy { it.chapter_number }
                        ?.also { stored -> LnoriChapters.uniqueNames(stored.map { it.name }).forEachIndexed { i, name -> stored[i].name = name } }
                        ?: fetchPermits.withPermit {
                            LnoriChapters.chapters(volume, base, fetchBook(volume.path)).map { it.toSChapter() }
                        }
                }
            }.awaitAll()
        }.flatten().reversed()
    }

    private fun LnoriChapters.Chapter.toSChapter() = SChapter.create().also {
        it.url = url
        it.name = name
        it.chapter_number = number
    }

    /** Book pages are whole volumes; keep the last couple parsed so reading through one fetches it once. */
    private val bookCache = object : LinkedHashMap<String, LnoriBook>(BOOK_CACHE_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LnoriBook>) = size > BOOK_CACHE_SIZE
    }

    private suspend fun fetchBook(path: String): LnoriBook {
        synchronized(bookCache) { bookCache[path] }?.let { return it }
        val book = LnoriBook.parse(client.get(baseUrl + path, headers, Fetch.DOCUMENT).asJsoup())
        synchronized(bookCache) { bookCache[path] = book }
        return book
    }

    // ======================== Pages ========================

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, baseUrl + chapter.url))

    // ======================== Novel Content ========================

    override suspend fun fetchPageText(page: Page): String {
        val url = (if (page.url.startsWith("http")) page.url else baseUrl + page.url).toHttpUrl()
        val part = fetchBook(url.encodedPath).partFor(url.fragment)
            ?: throw Exception("Section ${url.fragment} not found in ${url.encodedPath}")
        return part.html
    }

    // ======================== Filters ========================

    override fun getFilterList(data: JsonElement?): FilterList {
        val header = Filter.Header("Search is performed locally from homepage data")
        val separator = Filter.Separator()

        // getFilterList() isn't a suspend fun (runs on the caller's thread) - never block it on
        // a network call. Use whatever's cached from a prior browse/search instead.
        val cachedTags = loadCachedTags()
        val cachedAuthors = loadCachedAuthors()

        val tagGroup: Filter<*> = if (cachedTags.isNotEmpty()) TagFilter("Tags", cachedTags) else SimpleText("Tags (comma separated)")

        val authorSelect: Filter<*> = if (cachedAuthors.isNotEmpty()) {
            val values = arrayOf("Any") + cachedAuthors.toTypedArray()
            AuthorSelect("Author", values)
        } else {
            SimpleText("Author")
        }

        // Keep free-text author input as quick alternative
        val authorText = SimpleText("Author (text)")

        val minVolumes = MinVolumesFilter("Minimum Volumes")
        val sort = SortFilter("Sort By", sortOptions)

        return FilterList(
            header,
            separator,
            tagGroup,
            authorSelect,
            authorText,
            minVolumes,
            sort,
        )
    }

    private class TagTriState(name: String, val value: String) : Filter.TriState(name)

    private class TagFilter(name: String, tags: List<String>) : Filter.Group<TagTriState>(name, tags.map { TagTriState(it, it) })

    private class SimpleText(name: String) : Filter.Text(name)

    private class AuthorSelect(name: String, values: Array<String>) : Filter.Select<String>(name, values)

    private class MinVolumesFilter(name: String) : Filter.Text(name)

    private class SortFilter(name: String, values: Array<String>) : Filter.Select<String>(name, values)

    private val sortOptions = arrayOf(
        "Popularity",
        "Newest",
        "Oldest",
        "Title A-Z",
        "Title Z-A",
        "Most Volumes",
    )

    companion object {
        private const val DAY_MILLIS = 24 * 60 * 60 * 1000L
        private const val BOOK_CACHE_SIZE = 2
        private const val LIBRARY_CACHE_KEY = "lnori_library_cache"
        private const val LIBRARY_CACHE_TIME_KEY = "lnori_library_cache_time"
        private const val FILTERS_TAGS_KEY = "lnori_tags_cache"
        private const val FILTERS_AUTHORS_KEY = "lnori_authors_cache"
        private const val FILTERS_CACHE_TIME_KEY = "lnori_filters_cache_time"
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = "lnori_clear_cache"
            title = "Clear cached library data"
            summary = "Toggle to clear cached series, tags, and authors. They will be rebuilt from the next library load."
            setDefaultValue(false)
            setOnPreferenceChangeListener { _, _ ->
                clearLibraryCache()
                true
            }
        }.also(screen::addPreference)
    }
}
