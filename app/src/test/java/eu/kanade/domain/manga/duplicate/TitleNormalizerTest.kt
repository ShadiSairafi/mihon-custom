package eu.kanade.domain.manga.duplicate

import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class TitleNormalizerTest {

    @Test
    fun `normalizes brackets season suffixes and punctuation`() {
        TitleNormalizer.normalizeTitle("Solo Leveling (Official)") shouldBe "solo leveling"
        TitleNormalizer.normalizeTitle("Omniscient Reader’s Viewpoint [Manhwa]") shouldBe "omniscient readers viewpoint"
        TitleNormalizer.normalizeTitle("The Beginning After the End - Season 2") shouldBe "the beginning after the end"
        TitleNormalizer.compactKey(TitleNormalizer.normalizeTitle("Nano Machine")) shouldBe "nanomachine"
    }

    @Test
    fun `extracts alternate titles from descriptions`() {
        val desc = """
            Alternative: Return of the Blossoming Blade / 화산귀환 ; Volcanic Return
            After Chung Myung defeated the Heavenly Demon...
        """.trimIndent()

        val alts = TitleNormalizer.extractAltTitlesFromDescription(desc)
        alts shouldContain "Return of the Blossoming Blade"
        alts shouldContain "화산귀환"
        alts shouldContain "Volcanic Return"
    }

    @Test
    fun `fuzzy title matcher accepts close variants and rejects template collisions`() {
        val a = TitleNormalizer.normalizeTitle("Omniscient Reader")
        val b = TitleNormalizer.normalizeTitle("Omniscient Reader's Viewpoint")
        TitleNormalizer.computeFuzzyTitleScore(
            a,
            TitleNormalizer.significantTokens(a),
            b,
            TitleNormalizer.significantTokens(b),
        ) shouldBeGreaterThan 0.80

        val x = TitleNormalizer.normalizeTitle("Return of the Mount Hua Sect")
        val y = TitleNormalizer.normalizeTitle("Return of the Disaster Class Hero")
        TitleNormalizer.computeFuzzyTitleScore(
            x,
            TitleNormalizer.significantTokens(x),
            y,
            TitleNormalizer.significantTokens(y),
        ) shouldBeLessThan 0.50
    }

    @Test
    fun `synopsis shingles match copied descriptions`() {
        val desc1 = "Chung Myung, the 13th Disciple of the Great Flowery Mountain Sect and one of the greatest swordsmen in the world, defeated Chun Ma who brought destruction upon the martial world. After the battle he breathed his last breath atop the mountain."
        val desc2 = "Alternative: Volcanic Return\nChung Myung, the 13th Disciple of the Great Flowery Mountain Sect and one of the greatest swordsmen in the world, defeated Chun Ma who brought destruction upon the martial world. After the battle he breathed his last breath."

        val (jaccard, shared) = TitleNormalizer.synopsisSimilarity(
            TitleNormalizer.descriptionShingles(desc1),
            TitleNormalizer.descriptionShingles(desc2),
        )
        jaccard shouldBeGreaterThan 0.60
        (shared >= 10) shouldBe true
    }
}
