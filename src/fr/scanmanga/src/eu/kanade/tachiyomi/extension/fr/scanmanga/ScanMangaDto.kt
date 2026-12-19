package eu.kanade.tachiyomi.extension.fr.scanmanga

import keiyoushi.source.model.SManga
import keiyoushi.source.model.getUrlWithoutDomain
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class PageDto(
    val f: String, // filename
    val e: String, // extension
)

@Serializable
class UrlPayload(
    private val dN: String,
    private val s: String,
    private val v: String,
    private val c: String,
    private val p: Map<String, PageDto>,
) {
    fun imageUrls(): List<String> {
        val baseUrl = "https://$dN/$s/$v/$c"
        return p.entries
            .mapNotNull { (key, page) -> key.toIntOrNull()?.let { it to "$baseUrl/${page.f}.${page.e}" } }
            .sortedBy { it.first } // sort by page index
            .map { it.second }
    }
}

@Serializable
class LelCall(
    val url: String,
    val headers: Map<String, String>,
    val body: String,
)

@Serializable
class MangaSearchDto(
    val title: List<MangaItemDto>?,
)

@Serializable
class MangaItemDto(
    @SerialName("nom_match") val nomMatch: String,
    val url: String,
    val image: String,
)

fun MangaItemDto.toSManga(baseImageUrl: String) = SManga(
    url = getUrlWithoutDomain(url),
    title = nomMatch,
    thumbnailUrl = "$baseImageUrl/$image",
)

@Serializable
class TopRequest(
    private val offset: Int,
    private val limit: Int,
    private val top: String,
)

@Serializable
class TopSeriesConfig(
    val offset: Int,
    val limit: Int,
    val max: Int,
    val top: String,
)
