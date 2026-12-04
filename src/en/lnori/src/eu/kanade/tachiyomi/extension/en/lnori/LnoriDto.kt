package eu.kanade.tachiyomi.novelextension.en.lnori

import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.serialization.Serializable

/** The series page's `application/ld+json` block. */
@Serializable
class SeriesDto(
    private val name: String,
    private val author: AuthorDto? = null,
    private val description: String? = null,
    private val genre: String? = null,
    private val image: String? = null,
    val hasPart: List<PartDto> = emptyList(),
) {
    fun toSManga() = SManga.create().apply {
        title = name
        author = this@SeriesDto.author?.name
        description = this@SeriesDto.description
        genre = this@SeriesDto.genre
        thumbnail_url = image
    }
}

@Serializable
class AuthorDto(val name: String)

@Serializable
class PartDto(val name: String, val url: String)
