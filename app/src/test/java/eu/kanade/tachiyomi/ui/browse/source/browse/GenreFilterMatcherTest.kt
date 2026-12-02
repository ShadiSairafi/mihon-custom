package eu.kanade.tachiyomi.ui.browse.source.browse

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test

class GenreFilterMatcherTest {

    private class TestCheckBox(name: String) : Filter.CheckBox(name)
    private class TestTriState(name: String) : Filter.TriState(name)
    private class TestGroup(name: String, state: List<Filter<*>>) : Filter.Group<Filter<*>>(name, state)
    private class TestSelect<V>(name: String, values: Array<V>) : Filter.Select<V>(name, values)
    private class TestText(name: String) : Filter.Text(name)
    private class CustomGenreOption(val label: String, val slug: String) {
        override fun toString(): String = label
    }

    @Test
    fun `matches Select with Pair options and custom objects`() {
        val pairSelect = TestSelect(
            "Genre",
            arrayOf(
                "All" to "",
                "Martial Arts" to "martial-arts",
                "Science Fiction" to "sci-fi",
            ),
        )
        val filters = FilterList(pairSelect)

        val result = GenreFilterMatcher.applyGenre(filters, "Sci-Fi")

        result.shouldBeInstanceOf<GenreMatchResult.Matched>()
        result.matchedLabel shouldBe "Science Fiction"
        pairSelect.state shouldBe 2
    }

    @Test
    fun `matches Select with custom object toString`() {
        val select = TestSelect(
            "Genres",
            arrayOf(
                CustomGenreOption("All", ""),
                CustomGenreOption("Slice of Life (124)", "slice-of-life"),
            ),
        )
        val filters = FilterList(select)

        val result = GenreFilterMatcher.applyGenre(filters, "Slice-of-Life")

        result.shouldBeInstanceOf<GenreMatchResult.Matched>()
        select.state shouldBe 1
    }

    @Test
    fun `matches nested groups and aliases across TriState and CheckBox`() {
        val shonen = TestTriState("Shonen")
        val yaoi = TestCheckBox("Yaoi")
        val nested = TestGroup("Demographics", listOf(shonen))
        val root = TestGroup("Genres", listOf(nested, yaoi))
        val filters = FilterList(root)

        val r1 = GenreFilterMatcher.applyGenre(filters, "Shounen")
        r1.shouldBeInstanceOf<GenreMatchResult.Matched>()
        shonen.state shouldBe Filter.TriState.STATE_INCLUDE

        val r2 = GenreFilterMatcher.applyGenre(filters, "Boys' Love")
        r2.shouldBeInstanceOf<GenreMatchResult.Matched>()
        yaoi.state shouldBe true
    }

    @Test
    fun `falls back to genre Text filter when no checkbox or select matches`() {
        val authorText = TestText("Author")
        val tagText = TestText("Include Tags")
        val filters = FilterList(authorText, tagText)

        val result = GenreFilterMatcher.applyGenre(filters, "Reincarnation")

        result.shouldBeInstanceOf<GenreMatchResult.Matched>()
        tagText.state shouldBe "Reincarnation"
        authorText.state shouldBe ""
    }

    @Test
    fun `detects Madara lazy reload header hint`() {
        val filters = FilterList(
            Filter.Header("Press 'Reset' to attempt to show genres"),
        )
        GenreFilterMatcher.needsLazyReload(filters) shouldBe true
    }

    @Test
    fun `extracts available genres and suggests matches`() {
        val filters = FilterList(
            TestGroup(
                "Genres",
                listOf(
                    TestCheckBox("Action"),
                    TestCheckBox("Martial Arts"),
                    TestCheckBox("Science Fiction"),
                    TestCheckBox("Reincarnation"),
                ),
            ),
        )

        val available = GenreFilterMatcher.extractAvailableGenres(filters)
        available shouldContain "Martial Arts"

        val suggestions = GenreFilterMatcher.suggestGenres(available, "sci-fi")
        suggestions shouldContain "Science Fiction"

        GenreFilterMatcher.extractExplicitGenreQuery("genre: Martial Arts") shouldBe "Martial Arts"
    }
}
