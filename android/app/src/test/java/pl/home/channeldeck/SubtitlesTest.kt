package pl.home.channeldeck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SubtitlesTest {
    private val film = SubQuery("603", "The Matrix", "1999")
    private val episode = SubQuery("1396", "Breaking Bad", "2008", 1, 5)
    private fun srt(t: String) = "1\r\n00:00:01,000 --> 00:00:04,500\r\n$t\r\n\r\n"
    private fun zip(vararg files: Pair<String, ByteArray>) = ByteArrayOutputStream().also { o ->
        ZipOutputStream(o).use { z -> files.forEach { z.putNextEntry(ZipEntry(it.first)); z.write(it.second); z.closeEntry() } }
    }.toByteArray()
    private fun ok(body: String) = SubReply(200, body.toByteArray())

    @Test fun parsesSrtAndShowsTheRightLine() {
        val c = SubText.cues(SubFile(srt("<i>Hello</i>\r\nNeo") + "2\n00:01:00.000 --> 00:01:02.000\n{\\an8}Bye\n", "srt"))
        assertEquals(2, c.size)
        assertEquals("Hello\nNeo", SubText.at(c, 1000))
        assertEquals("", SubText.at(c, 4500))
        assertEquals("", SubText.at(c, 0))
        assertEquals("Bye", SubText.at(c, 61_000))
    }

    @Test fun parsesAss() {
        val c = SubText.cues(SubFile("[Script Info]\n[Events]\nDialogue: 0,0:00:02.50,0:00:05.00,Default,,0,0,0,,{\\i1}One, two\\Nthree\n", "ass"))
        assertEquals("One, two\nthree", SubText.at(c, 3000))
        assertEquals(2500L, c[0].start)
    }

    @Test fun decodesOldPolishFiles() {
        val s = "Zażółć gęślą jaźń"
        assertEquals(s, SubText.decode(s.toByteArray(charset("windows-1250")), "PL"))
        assertEquals(s, SubText.decode(s.toByteArray(), "PL"))
        assertEquals("Привет", SubText.decode("Привет".toByteArray(charset("windows-1251")), "RU"))
    }

    @Test fun picksTheEpisodeFromASeasonPack() {
        val pack = zip("Show.S01E04.srt" to srt("four").toByteArray(), "../Show.S01E05.srt" to srt("five").toByteArray(), "read me.url" to ByteArray(3))
        assertEquals("five", SubText.cues(SubArchive.pick(pack, episode, "EN", true))[0].text)
        try { SubArchive.pick(zip("Show.S01E04.srt" to srt("four").toByteArray()), episode, "EN", true); fail() } catch (e: SubError) {}
        try { SubArchive.pick(zip("notes.nfo" to ByteArray(3)), film, "EN", false); fail() } catch (e: SubError) {}
    }

    @Test fun languagesKeepTheirOrderAndNeverRunEmpty() {
        assertEquals(listOf("PL", "EN"), SubLang.parse(null))
        assertEquals(listOf("EN", "DE"), SubLang.parse("EN,xx,DE"))
        assertEquals(listOf("EN"), SubLang.toggle(listOf("EN"), "EN"))
        assertEquals(listOf("EN", "PL"), SubLang.toggle(listOf("EN"), "PL"))
    }

    @Test fun searchesByIdAndOrdersByPreference() {
        val asked = ArrayList<String>()
        val c = SubDl("k") { url -> asked.add(url); ok("""{"status":true,"subtitles":[
            {"language":"EN","release_name":"en","url":"/subtitle/1.zip"},
            {"language":"DE","release_name":"de","url":"/subtitle/2.zip"},
            {"language":"PL","release_name":"pl-hi","hi":true,"url":"/subtitle/3.zip"},
            {"language":"PL","release_name":"pl","url":"/subtitle/4.zip"}]}""") }
        assertEquals(listOf("pl", "pl-hi", "en"), c.search(film, listOf("PL", "EN")).map { it.release })
        assertEquals(1, asked.size)
        assertTrue(asked[0].contains("tmdb_id=603") && asked[0].contains("type=movie") && asked[0].contains("languages=PL%2CEN"))
    }

    @Test fun fallsBackToTheNameButNotToAnotherYear() {
        val c = SubDl("k") { url -> if (url.contains("tmdb_id")) ok("""{"status":false,"error":"can't find movie or tv"}""")
            else ok("""{"status":true,"results":[{"year":1970}],"subtitles":[{"language":"PL","release_name":"x","url":"/subtitle/1.zip"}]}""") }
        assertTrue(c.search(film, listOf("PL")).isEmpty())
        assertEquals(1, c.search(film.copy(year = "1970"), listOf("PL")).size)
    }

    @Test fun takesTheSingleEpisodeFileFromAPackResult() {
        val c = SubDl("k") { url ->
            assertTrue(url.contains("season_number=1") && url.contains("episode_number=5") && url.contains("unpack=1"))
            ok("""{"status":true,"subtitles":[{"language":"EN","release_name":"S01 pack","full_season":true,"url":"/subtitle/pack.zip","unpack_files":[
              {"season":1,"episode":4,"name":"S01E04.srt","url":"/subtitle/p/e4"},{"season":1,"episode":5,"name":"S01E05.srt","url":"/subtitle/p/e5"}]}]}""") }
        val r = c.search(episode, listOf("EN")).single()
        assertEquals("/subtitle/p/e5", r.path)
        assertEquals(false, r.seasonPack)
    }

    @Test fun downloadsOnlyFromSubdlAndExplainsErrors() {
        val c = SubDl("k") { url -> assertEquals("https://dl.subdl.com/subtitle/9.zip?api_key=k", url); SubReply(200, zip("a.srt" to srt("hi").toByteArray())) }
        assertEquals("hi", SubText.cues(c.download(SubResult("EN", "", "/subtitle/9.zip?api_key=old", false, false), film))[0].text)
        try { c.download(SubResult("EN", "", "https://evil.example/x", false, false), film); fail() } catch (e: SubError) {}
        try { SubDl("") { ok("") }.search(film, listOf("EN")); fail() } catch (e: SubError) { assertTrue(e.message!!.contains("key")) }
        try { SubDl("k") { SubReply(429, """{"error":"daily_limit"}""".toByteArray()) }.search(film, listOf("EN")); fail() } catch (e: SubError) { assertTrue(e.message!!.contains("limit")) }
    }
}
