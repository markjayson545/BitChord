package com.music.bitchord

import com.music.bitchord.data.lyrics.KuGou
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.lyrics.LyricsQuery
import com.music.bitchord.data.lyrics.ProviderLyrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [KuGou]'s header/footer credit stripping — see [KuGou.stripCredits]. The
 * fixture below is a live `lyrics.kugou.com/download` response for
 * "Heartbreak Anniversary" (Giveon), captured while building this source, so
 * this is what the real header block actually looks like: a non-stamped
 * `[id:]`/`[ti:]`/`[ar:]`/`[al:]`/`[by:]` preamble, then three stamped lines —
 * the title repeated, a "Lyrics by：" credit, and a "Composed by：" credit —
 * before the first sung word.
 */
class KuGouTest {

    private val fixture = """
        [id:${'$'}00000000]
        [ti:Heartbreak Anniversary]
        [ar:Giveon]
        [al:Heartbreak Anniversary]
        [by:]
        [00:00.00]Heartbreak Anniversary - GIVĒON
        [00:04.12]Lyrics by：Giveon Evans/Varren Wade/Sevn Thomas
        [00:08.24]Composed by：Giveon Evans/Varren Wade/Sevn Thomas/Maneesh
        [00:12.36]Ooh
        [00:15.90]Balloons are deflated
        [00:19.73]Guess they look lifeless like me
        [03:04.12]'Cause I think of you think of you
        [03:07.90]Ooh ooh ooh-ooh
    """.trimIndent()

    private fun strip(text: String): String = with(KuGou) { text.stripCredits() }

    @Test
    fun `drops the unstamped header tags entirely`() {
        val stripped = strip(fixture)
        assertFalse(stripped.contains("[id:"))
        assertFalse(stripped.contains("[ti:"))
        assertFalse(stripped.contains("[by:]"))
    }

    @Test
    fun `cuts everything through the last credit line, title restated and all`() {
        val stripped = strip(fixture)
        assertFalse("title-as-lyric line", stripped.contains("GIVĒON"))
        assertFalse("Lyrics by credit", stripped.contains("Lyrics by"))
        assertFalse("Composed by credit", stripped.contains("Composed by"))
        assertTrue("first real line survives", stripped.startsWith("[00:12.36]Ooh"))
    }

    @Test
    fun `real sung lines after the header survive untouched`() {
        val stripped = strip(fixture)
        assertTrue(stripped.contains("[00:15.90]Balloons are deflated"))
        assertTrue(stripped.contains("[00:19.73]Guess they look lifeless like me"))
    }

    @Test
    fun `the outro is not mistaken for a credit and cut`() {
        val stripped = strip(fixture)
        assertTrue(stripped.contains("[03:07.90]Ooh ooh ooh-ooh"))
    }

    @Test
    fun `a lyric with no credit block anywhere is left whole`() {
        val clean = """
            [00:01.00]first line
            [00:05.00]second line
        """.trimIndent()
        assertEquals(clean, strip(clean))
    }

    @Test
    fun `empty input yields empty output`() {
        assertEquals("", strip(""))
    }

    private fun instrumental(text: String): Boolean = with(KuGou) { text.isInstrumentalNotice() }

    @Test
    fun `the pure-music notice is recognised as no lyrics`() {
        assertTrue(instrumental("[00:00.00]纯音乐，请欣赏"))
        assertTrue(instrumental("[00:00.00]纯音乐,请欣赏"))
        assertTrue(instrumental("[00:00.00]此歌曲为没有填词的纯音乐，请您欣赏"))
    }

    @Test
    fun `real lyrics are not mistaken for the notice`() {
        assertFalse(instrumental(strip(fixture)))
        assertFalse(instrumental("[00:00.00]纯音乐，请欣赏\n[00:05.00]first sung line"))
        assertFalse(instrumental(""))
    }

    @Test
    fun `QQ's notice relayed through BetterLyrics Portato is no lyrics either`() {
        // A QRC line as Portato sends it, every character stamped.
        val qrc = "此歌曲为没有填词的纯音乐，请您欣赏".mapIndexed { i, c -> "$c(${i * 300},300)" }
            .joinToString("", prefix = "[0,5100]")
        val lines = ProviderLyrics.parse(qrc)!!
        assertTrue(KuGou.isInstrumentalNotice(lines))
        assertFalse(KuGou.isInstrumentalNotice(lines + LyricLine(6000, "first sung line")))
        assertFalse(KuGou.isInstrumentalNotice(emptyList()))
    }

    @Test
    fun `filters kugou songs and keyword candidates by edition and feat`() {
        val query = LyricsQuery.from("Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", "Taylor Swift", durationMs = 200_000L)
        val soloSong = KuGou.SearchSongResponse.Info(hash = "h1", duration = 200, songname = "Bad Blood (Taylor's Version)", singername = "Taylor Swift")
        val featSong = KuGou.SearchSongResponse.Info(hash = "h2", duration = 200, songname = "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", singername = "Taylor Swift")
        assertEquals(listOf("h2"), KuGou.filterSongs(listOf(soloSong, featSong), query).map { it.hash })

        val soloCand = KuGou.Candidate(id = "c1", accesskey = "k1", song = "Bad Blood (Taylor's Version)", singer = "Taylor Swift", duration = 200_000)
        val featCand = KuGou.Candidate(id = "c2", accesskey = "k2", song = "Bad Blood (Taylor's Version)", singer = "Taylor Swift, Kendrick Lamar", duration = 200_000)
        assertEquals("c2", KuGou.filterCandidates(listOf(soloCand, featCand), query)?.id)
    }
}
