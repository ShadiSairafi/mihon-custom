package tachiyomi.domain.manga.model

data class MangaWithReadCount(
    val manga: Manga,
    val chapterCount: Long,
    val readCount: Long,
)
