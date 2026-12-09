package io.github.realkhfan.onda.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder

/** Covers when no catalog song fits: Apple's and MusicBrainz's answers, and a pasted link. */
class CoversTest {
    @Test fun musicBrainzKeepsGoodMatchesAsCoverArtArchiveLinks() {
        val json = """{"release-groups":[
            {"id":"0b8f8c3e-5a5f-4a7b-9c41-111111111111","score":100,"title":"Menhera EP","artist-credit":[{"name":"takayan"}]},
            {"id":"0b8f8c3e-5a5f-4a7b-9c41-222222222222","score":40,"title":"Something else","artist-credit":[{"name":"x"}]},
            {"id":"not-an-id","score":100,"title":"Bad"}]}"""
        val c = Covers.parseMusicBrainz(json)
        assertEquals(1, c.size)
        assertEquals("https://coverartarchive.org/release-group/0b8f8c3e-5a5f-4a7b-9c41-111111111111/front-500", c[0].full)
        assertEquals("Menhera EP · takayan", c[0].label)
        assertTrue(Covers.parseMusicBrainz("""{"error":"x"}""").isEmpty())
    }

    @Test fun theSearchQuotesNamesSafely() {
        val q = URLDecoder.decode(Covers.musicBrainzUrl("takayan", "All \"humans\""), "UTF-8")
        assertTrue(q, q.contains("""releasegroup:"All \"humans\"" AND artist:"takayan""""))
        assertTrue(URLDecoder.decode(Covers.musicBrainzUrl("Daegho", ""), "UTF-8").contains("""query=artist:"Daegho"&"""))
    }

    @Test fun appleGivesBigCovers() {
        val c = Covers.parseApple("""{"results":[{"collectionName":"Sea","artistName":"Lumen Trio","artworkUrl100":"https://is1.mzstatic.com/x/100x100bb.jpg"},{"collectionName":"No art"}]}""")
        assertEquals(listOf("https://is1.mzstatic.com/x/600x600bb.jpg"), c.map { it.full })
        assertEquals("https://is1.mzstatic.com/x/250x250bb.jpg", c[0].thumb)
    }

    @Test fun onlyHttpsLinksArePasted() {
        assertEquals("https://example.org/cover.jpg", Covers.pasted("  https://example.org/cover.jpg "))
        assertNull(Covers.pasted("http://example.org/cover.jpg"))
        assertNull(Covers.pasted("https://example.org/a b.jpg"))
        assertNull(Covers.pasted("file:///sdcard/x.jpg"))
    }
}
