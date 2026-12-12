package eu.kanade.tachiyomi.multisrc.pam

import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.lib.i18n.Intl
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.WebViewScope
import keiyoushi.utils.applicationContext
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.buffer
import okio.source
import java.io.File
import java.io.IOException
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

abstract class Pam :
    KeiSource(),
    ConfigurableSource {

    private val preferences by getPreferencesLazy {
        if (contains(OLD_HIDE_PREMIUM_PREF)) edit().remove(OLD_HIDE_PREMIUM_PREF).apply()
    }

    protected val intl = Intl(
        language = lang,
        baseLanguage = "en",
        availableLanguages = setOf("en", "fr"),
        classLoader = this::class.java.classLoader!!,
    )

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = apply {
        addInterceptor(::pageInterceptor)
    }

    private val siteView = SiteView(baseUrl, { headers["User-Agent"]!! }, ::webViewOriginMatchedHeaders) { client }

    protected open fun webViewOriginMatchedHeaders(): Map<String, String> = emptyMap()

    override suspend fun getPopularMangaList(page: Int): MangasPage = getSearchMangaList(page, "", popularFilters)

    override suspend fun getLatestMangaList(page: Int): MangasPage = getSearchMangaList(page, "", latestFilters)

    protected abstract val popularFilters: FilterList
    protected abstract val latestFilters: FilterList

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("library")
            if (query.isNotBlank()) addQueryParameter("search", query.trim())

            filters.filterIsInstance<TriStateGroupFilter>().forEach { group ->
                val kind = if (group is TypeGroupFilter) "types" else "genres"
                group.included.takeIf { it.isNotEmpty() }?.also { addQueryParameter("include_$kind", it.joinToString(",")) }
                group.excluded.takeIf { it.isNotEmpty() }?.also { addQueryParameter("exclude_$kind", it.joinToString(",")) }
            }
            filters.firstInstanceOrNull<CheckBoxGroup>()?.also { status ->
                if (status.checked.isNotEmpty()) addQueryParameter("status", status.checked.joinToString(","))
            }
            filters.filterIsInstance<NumberFilter>().forEach { number ->
                number.value?.also { addQueryParameter(number.parameter, it.toString()) }
            }
            filters.firstInstanceOrNull<SortFilter>()?.also { sort ->
                addQueryParameter("orderby", sort.sort)
                if (sort.ascending) addQueryParameter("order", "asc")
            }
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()

        val library = siteView.drive(url.toString(), "(${siteView.asset("library.js")})($SETTLE_MS)") { _, result ->
            Step.Done(result.parseAs<LibraryPage>())
        }
        return MangasPage(
            mangas = library.items.map { it.toSManga(COVER_FRAGMENT) },
            hasNextPage = library.hasNextPage,
        )
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/serie/${manga.url}"

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val segments = url.pathSegments
        if (segments.size < 2 || segments[0] != "serie") return null
        val manga = SManga.create().apply { this.url = segments[1] }
        return getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga()
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = readSerie(manga, chapters, fetchChapters)

    /** Reads the series page: its details from both tabs, then each page of its chapter list through the site's pager. */
    private suspend fun readSerie(manga: SManga, known: List<SChapter>, withChapters: Boolean): SMangaUpdate {
        var synopsis: String? = null
        val rows = linkedMapOf<String, SeriePage.Row>()
        var lastFirst: String? = null
        var lastClickedFirst: String? = null
        var lastInfoTapAt = 0L
        var lastNextActionAt = 0L
        var infoActionPending = false
        var nextActionPendingFor: String? = null

        val serie = siteView.drive(getMangaUrl(manga), "(${siteView.asset("serie.js")})()") { _, result ->
            val page = result.parseAs<SeriePage>()
            val first = page.chapters.firstOrNull()?.path
            if (first != null && first != lastFirst) {
                lastFirst = first
                lastClickedFirst = null
                nextActionPendingFor = null
                lastNextActionAt = 0L
                page.chapters.forEach { rows[it.path] = it }
            }
            if (page.synopsis != null) synopsis = page.synopsis
            if (page.info != null) infoActionPending = false
            // Status, year and alternative titles are on the Information tab
            if (page.infoTab) {
                val now = System.currentTimeMillis()
                if (!infoActionPending && now - lastInfoTapAt >= INFO_TAP_RETRY_MS) {
                    lastInfoTapAt = now
                    infoActionPending = true
                    return@drive clickSerieControl("info") {
                        infoActionPending = false
                        lastInfoTapAt = System.currentTimeMillis()
                    }
                }
                return@drive Step.Wait
            }
            if (page.info == null || !withChapters) return@drive if (page.info != null) Step.Done(page) else Step.Wait
            if (page.chapterCount == 0) return@drive Step.Done(page)
            if (first == null) return@drive Step.Wait
            when {
                page.next && nextActionPendingFor == first -> Step.Wait
                page.next && (lastClickedFirst != first || System.currentTimeMillis() - lastNextActionAt >= NEXT_ACTION_RETRY_MS) -> {
                    val now = System.currentTimeMillis()
                    lastClickedFirst = first
                    nextActionPendingFor = first
                    lastNextActionAt = now
                    clickSerieControl("next") {
                        if (nextActionPendingFor == first) {
                            nextActionPendingFor = null
                            lastNextActionAt = System.currentTimeMillis()
                        }
                    }
                }
                page.next -> Step.Wait
                else -> Step.Done(page)
            }
        }

        val details = SManga.create().apply {
            url = manga.url
            title = serie.title
            thumbnailUrl = serie.cover?.let { "$it#$COVER_FRAGMENT" }
            val info = serie.info!!
            author = info.author.joinToString().ifEmpty { null }
            artist = info.artist.joinToString().ifEmpty { null }
            genres = (serie.types + info.genres).distinct()
            status = when (info.status) {
                "ongoing", "upcoming" -> SManga.Status.ONGOING
                "finished" -> SManga.Status.COMPLETED
                "dropped" -> SManga.Status.CANCELLED
                "onhold" -> SManga.Status.ON_HIATUS
                else -> SManga.Status.UNKNOWN
            }
            description = MarkdownDescription.Builder().apply {
                rating(serie.rating?.substringBefore("/")?.toFloatOrNull())
                info(info.year?.let { "${intl["release_year"]}: $it" })
                description(synopsis)
                field(intl["translated_by"], serie.teams)
                altTitles(info.altTitles, intl["alternative_names"])
            }.build()
        }
        if (!withChapters) return SMangaUpdate(details, known)

        // Ages are rounded down to days, weeks, months or years, so a chapter keeps the date it was first stored with
        val stored = known.associate { it.url to it.dateUpload }
        val now = System.currentTimeMillis()
        val showPremium = preferences.getBoolean(SHOW_PREMIUM_PREF, false)
        val chapters = rows.values
            .filter { showPremium || !it.premium }
            .map { row ->
                SChapter.create().apply {
                    url = row.path
                    name = buildString {
                        if (row.premium || row.account) append("🔒 ")
                        append(row.name)
                        row.title?.takeIf { it != row.name }?.let { append(" - ", it) }
                    }
                    dateUpload = stored[row.path]?.takeIf { it > 0 } ?: row.age?.let { ageMillis(it) }?.let { now - it } ?: 0L
                }
            }
        return SMangaUpdate(details, chapters)
    }

    /** Triggers the same control the page reader found while inspecting the rendered DOM. */
    private fun WebViewScope<SeriePage>.clickSerieControl(action: String, onResult: () -> Unit): Step<SeriePage> = Step.Act { done ->
        val script = "(${siteView.asset("serie.js")})(\"$action\")"
        evaluateJs(script) { onResult() }
        later(DOM_ACTION_WAIT_MS, done)
    }

    /** The age the site's chapter list shows, in any of its languages, as milliseconds. */
    private fun ageMillis(age: String): Long? {
        if (age in NOW_WORDS) return 0
        if (age in YESTERDAY_WORDS) return 1.days.inWholeMilliseconds
        val match = AGE_REGEX.matchEntire(age) ?: return null
        val count = match.groupValues[1].toLong()
        val unit = AGE_UNITS[match.groupValues[2]] ?: return null
        return count * unit.inWholeMilliseconds
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val capture = capture(getChapterUrl(chapter).toHttpUrl().encodedPath, 0)
        val count = capture.pageCount.await()
        return List(count) { index ->
            Page(index, imageUrl = "${getChapterUrl(chapter)}#$PAGE_FRAGMENT$index")
        }
    }

    private val captureScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val captures = linkedMapOf<String, ChapterCapture>()

    /** The chapter's open reader that can still deliver page [index], or a new one starting there. */
    @Synchronized
    private fun capture(chapterPath: String, index: Int): ChapterCapture {
        captures[chapterPath]?.takeIf { it.covers(index) }?.let { return it }
        captures.remove(chapterPath)?.close()
        while (captures.size >= MAX_CAPTURES) captures.remove(captures.keys.first())?.close()
        val dir = File(applicationContext.cacheDir, "pam-pages/${chapterPath.hashCode().toUInt()}-$index")
        return ChapterCapture("$baseUrl$chapterPath", index, siteView, dir, captureScope).also { captures[chapterPath] = it }
    }

    private val covers = Covers(baseUrl, File(applicationContext.cacheDir, "pam-covers/$id"), captureScope) { headers["User-Agent"]!! }

    /** Pages and covers come from the WebViews, never from the network. */
    private fun pageInterceptor(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.fragment == COVER_FRAGMENT) {
            val url = request.url.newBuilder().fragment(null).build().toString()
            val cover = awaitFile("Cover $url") { covers.get(url).await() }
            return fileResponse(request, cover.file, cover.type)
        }
        val index = request.url.fragment?.takeIf { it.startsWith(PAGE_FRAGMENT) }?.removePrefix(PAGE_FRAGMENT)?.toIntOrNull()
            ?: return chain.proceed(request)
        val file = awaitFile("Page ${index + 1} of ${request.url.encodedPath}") {
            capture(request.url.encodedPath, index).page(index).await()
        }
        return fileResponse(request, file, "image/jpeg")
    }

    private fun <T> awaitFile(context: String, block: suspend () -> T): T = try {
        runBlocking { withTimeout(PAGE_TIMEOUT) { block() } }
    } catch (e: TimeoutCancellationException) {
        throw IOException("Timed out after ${PAGE_TIMEOUT.inWholeMinutes} minutes waiting for $context. The reader may have stopped responding.", e)
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        throw IOException("$context failed: ${e.message ?: e.javaClass.simpleName}", e)
    } catch (e: Throwable) {
        throw IOException("$context failed unexpectedly: ${e.message ?: e.javaClass.simpleName}", e)
    }

    private fun fileResponse(request: Request, file: File, type: String) = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(file.source().buffer().asResponseBody(type.toMediaType(), file.length()))
        .build()

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = SHOW_PREMIUM_PREF
            title = intl["pref_show_premium_title"]
            summary = intl["pref_show_premium_summary"]
            setDefaultValue(false)
        }.also(screen::addPreference)
    }
}

private const val SETTLE_MS = 4000
private const val PAGE_FRAGMENT = "pam-page-"
private const val COVER_FRAGMENT = "pam-cover"
private const val MAX_CAPTURES = 2
private val PAGE_TIMEOUT = 5.minutes
private const val DOM_ACTION_WAIT_MS = 400L
private const val NEXT_ACTION_RETRY_MS = 5000L
private const val INFO_TAP_RETRY_MS = 5000L
private const val SHOW_PREMIUM_PREF = "pref_show_premium_chapters"
private const val OLD_HIDE_PREMIUM_PREF = "pref_hide_premium_chapters"

// The site's age formats, in the device's language: en "3 d", fr "3 j / 1 sem.", es "1 mes", de "3 T."; " min" and " h" in all
private val AGE_REGEX = Regex("""(\d+) (\S+)""")
private val NOW_WORDS = setOf("just now", "à l’instant", "ahora", "gerade eben")
private val YESTERDAY_WORDS = setOf("yesterday", "hier", "ayer", "gestern")
private val AGE_UNITS = mapOf(
    "min" to 1.minutes,
    "h" to 1.hours,
    "d" to 1.days, "j" to 1.days, "T." to 1.days,
    "w" to 7.days, "sem." to 7.days, "Wo." to 7.days,
    "mo" to 30.days, "mois" to 30.days, "mes" to 30.days, "meses" to 30.days, "Mon." to 30.days,
    "y" to 365.days, "an" to 365.days, "ans" to 365.days, "año" to 365.days, "años" to 365.days, "J." to 365.days,
)
