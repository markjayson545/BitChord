package com.music.bitchord.data.lyrics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LyricsQueryTest {

    @Test
    fun `preserves featured artist and edition in structured variants`() {
        val query = LyricsQuery.from(
            rawTitle = "Bad Blood (feat. Kendrick Lamar) (Taylor's Version) [Official Video]",
            rawArtist = "Taylor Swift - Topic",
            durationMs = 200_000L,
        )

        assertEquals("Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", query.uploadCleanedTitle)
        assertEquals("Bad Blood (Taylor's Version)", query.strippedTitle)
        assertEquals("Taylor Swift", query.searchArtist)
        assertEquals(listOf("Kendrick Lamar"), query.featuredArtists)
        assertEquals("Taylor Swift, Kendrick Lamar", query.fullArtist)
        assertEquals(
            listOf(
                "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)" to "Taylor Swift",
                "Bad Blood (Taylor's Version)" to "Taylor Swift, Kendrick Lamar",
            ),
            query.queryVariants(),
        )
    }

    @Test
    fun `unbracketed feat stops before trailing edition bracket`() {
        val query = LyricsQuery.from(
            rawTitle = "Bad Blood feat. Kendrick Lamar (Taylor's Version)",
            rawArtist = "Taylor Swift",
        )

        assertEquals("Bad Blood (Taylor's Version)", query.strippedTitle)
        assertEquals(listOf("Kendrick Lamar"), query.featuredArtists)
        assertEquals("Bad Blood (Taylor's Version)", "Bad Blood feat. Kendrick Lamar (Taylor's Version)".forLyricsSearch())
    }

    @Test
    fun `does not emit solo variant when featured artist is present`() {
        val query = LyricsQuery.from("Levitating (feat. DaBaby)", "Dua Lipa")
        val variants = query.queryVariants()
        assertEquals(2, variants.size)
        assertTrue(variants.none { (t, a) -> t == "Levitating" && a == "Dua Lipa" })
    }

    @Test
    fun `extracts Portuguese part credit without matching numeric Part 2`() {
        val pt = LyricsQuery.from("O Mundo É Mal (part. Clara Lima)", "Djonga")
        assertEquals(listOf("Clara Lima"), pt.featuredArtists)
        assertEquals("O Mundo É Mal", pt.strippedTitle)

        val num = LyricsQuery.from("Empire State of Mind (Part. 2)", "Alicia Keys")
        assertTrue(num.featuredArtists.isEmpty())
    }

    @Test
    fun `handles more qualifier in feat credit without breaking artist extraction`() {
        val query = LyricsQuery.from("Snow On The Beach (feat. More Lana Del Rey)", "Taylor Swift")
        assertEquals(listOf("Lana Del Rey"), query.featuredArtists)
        assertEquals("Taylor Swift, Lana Del Rey", query.fullArtist)
    }
}
