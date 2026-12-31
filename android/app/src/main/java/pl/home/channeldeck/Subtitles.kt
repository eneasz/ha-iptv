package pl.home.channeldeck

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipInputStream

// Subtitle search on SubDL (https://subdl.com) with the viewer's own free API key. No Android imports: unit-tested on the JVM.

/** What is playing, as far as the provider tells us. */
data class SubQuery(val tmdb: String, val title: String, val year: String, val season: Int = 0, val episode: Int = 0) {
    val isEpisode get() = episode > 0
}

data class SubResult(val language: String, val release: String, val path: String, val hearingImpaired: Boolean, val seasonPack: Boolean)

class SubError(message: String) : Exception(message)

/** The downloaded text (already decoded) and which parser it needs: "srt", "vtt" or "ass". */
data class SubFile(val text: String, val format: String)

data class SubCue(val start: Long, val end: Long, val text: String)

object SubLang {
    /** SubDL code -> English name, the order shown in Settings. */
    val ALL = linkedMapOf(
        "PL" to "Polish", "EN" to "English", "DE" to "German", "FR" to "French", "ES" to "Spanish", "IT" to "Italian",
        "UK" to "Ukrainian", "RU" to "Russian", "PT" to "Portuguese", "BR_PT" to "Portuguese (Brazil)", "NL" to "Dutch",
        "SV" to "Swedish", "NO" to "Norwegian", "DA" to "Danish", "FI" to "Finnish", "CS" to "Czech", "SK" to "Slovak",
        "HU" to "Hungarian", "RO" to "Romanian", "BG" to "Bulgarian", "HR" to "Croatian", "SR" to "Serbian", "SL" to "Slovenian",
        "LT" to "Lithuanian", "LV" to "Latvian", "ET" to "Estonian", "EL" to "Greek", "TR" to "Turkish", "AR" to "Arabic",
        "HE" to "Hebrew")
    val DEFAULT = listOf("PL", "EN")
    fun name(code: String) = ALL[code] ?: code
    fun parse(saved: String?): List<String> = saved?.split(',')?.filter { it in ALL }?.takeIf { it.isNotEmpty() } ?: DEFAULT
    /** Add at the end (lowest priority) or remove; at least one language always stays. */
    fun toggle(chosen: List<String>, code: String): List<String> =
        if (code !in chosen) chosen + code else if (chosen.size > 1) chosen - code else chosen

    fun charset(code: String): String = when (code) {
        "PL", "CS", "SK", "HU", "RO", "HR", "SL" -> "windows-1250"
        "SR", "RU", "UK", "BG" -> "windows-1251"
        "EL" -> "windows-1253"
        "TR" -> "windows-1254"
        "HE" -> "windows-1255"
        "AR" -> "windows-1256"
        "LT", "LV", "ET" -> "windows-1257"
        else -> "windows-1252"
    }
}

object SubText {
    fun decode(data: ByteArray, language: String): String {
        fun starts(vararg b: Int) = data.size >= b.size && b.indices.all { data[it] == b[it].toByte() }
        if (starts(0xEF, 0xBB, 0xBF)) return String(data, 3, data.size - 3, Charsets.UTF_8)
        if (starts(0xFF, 0xFE)) return String(data, 2, data.size - 2, Charsets.UTF_16LE)
        if (starts(0xFE, 0xFF)) return String(data, 2, data.size - 2, Charsets.UTF_16BE)
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString()
        } catch (e: Exception) { String(data, Charset.forName(SubLang.charset(language))) }
    }

    private val TIMING = Regex("(?:(\\d{1,2}):)?(\\d{1,2}):(\\d{2})[,.](\\d{1,3})\\s*-->\\s*(?:(\\d{1,2}):)?(\\d{1,2}):(\\d{2})[,.](\\d{1,3})")
    private val TAGS = Regex("<[^>]*>|\\{[^}]*\\}")
    private fun ms(h: String, m: String, s: String, f: String) = (h.toLongOrNull() ?: 0L) * 3_600_000 + m.toLong() * 60_000 + s.toLong() * 1000 + f.padEnd(3, '0').toLong()

    fun cues(f: SubFile): List<SubCue> = (if (f.format == "ass") ass(f.text) else srt(f.text)).filter { it.end > it.start && it.text.isNotEmpty() }.sortedBy { it.start }

    /** SRT and WebVTT: a timing line, then text up to the next empty line. */
    private fun srt(text: String): List<SubCue> {
        val out = ArrayList<SubCue>()
        val lines = text.lines()
        var i = 0
        while (i < lines.size) {
            val t = TIMING.find(lines[i]); i++
            if (t == null) continue
            val g = t.groupValues
            val body = ArrayList<String>()
            while (i < lines.size && lines[i].isNotBlank() && TIMING.find(lines[i]) == null) {
                body.add(lines[i].replace(TAGS, "").trim()); i++
            }
            out.add(SubCue(ms(g[1], g[2], g[3], g[4]), ms(g[5], g[6], g[7], g[8]), body.filter { it.isNotEmpty() }.joinToString("\n")))
        }
        return out
    }

    /** ASS / SSA: "Dialogue: layer,start,end,style,name,l,r,v,effect,text". */
    private fun ass(text: String): List<SubCue> = text.lines().mapNotNull { line ->
        if (!line.startsWith("Dialogue:")) return@mapNotNull null
        val p = line.removePrefix("Dialogue:").split(",", limit = 10)
        if (p.size < 10) return@mapNotNull null
        fun t(s: String): Long? = Regex("(\\d+):(\\d{2}):(\\d{2})\\.(\\d{1,3})").find(s)?.groupValues?.let { ms(it[1], it[2], it[3], it[4]) }
        val a = t(p[1]) ?: return@mapNotNull null; val b = t(p[2]) ?: return@mapNotNull null
        SubCue(a, b, p[9].replace(TAGS, "").replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ").trim())
    }

    /** The text on screen at `pos`. `cues` must be sorted by start. */
    fun at(cues: List<SubCue>, pos: Long): String {
        var lo = 0; var hi = cues.size
        while (lo < hi) { val mid = (lo + hi) / 2; if (cues[mid].start <= pos) lo = mid + 1 else hi = mid }
        val on = ArrayList<String>()
        var i = lo - 1
        while (i >= 0 && lo - i <= 8) { if (cues[i].end > pos) on.add(0, cues[i].text); i-- }
        return on.joinToString("\n")
    }
}

object SubArchive {
    private const val MAX_FILE = 8 * 1024 * 1024
    private val FORMATS = listOf("srt", "vtt", "ass", "ssa")

    /** 1 = names this episode, 0 = says nothing, -1 = names another episode. */
    fun episodeMatch(name: String, season: Int, episode: Int): Int {
        val m = Regex("(?i)(?<![a-z0-9])s(\\d{1,2})[ ._-]?e(\\d{1,3})(?!\\d)|(?<![a-z0-9])(\\d{1,2})x(\\d{2,3})(?![a-z0-9])").find(name) ?: return 0
        val s = m.groupValues[1].ifEmpty { m.groupValues[3] }.toInt(); val e = m.groupValues[2].ifEmpty { m.groupValues[4] }.toInt()
        return if (s == season && e == episode) 1 else -1
    }

    private fun readCapped(i: InputStream): ByteArray? {
        val out = ByteArrayOutputStream(); val buf = ByteArray(32 * 1024)
        while (true) { val n = i.read(buf); if (n < 0) break; out.write(buf, 0, n); if (out.size() > MAX_FILE) return null }
        return out.toByteArray()
    }

    /** A download is a zip (usual) or the subtitle itself. Entry names are only compared, never used as paths. */
    fun pick(data: ByteArray, q: SubQuery, language: String, seasonPack: Boolean): SubFile {
        val zip = data.size > 4 && data[0] == 'P'.code.toByte() && data[1] == 'K'.code.toByte()
        if (!zip) {
            val t = SubText.decode(data, language)
            val format = if (t.contains("[Script Info]")) "ass" else if (t.startsWith("WEBVTT")) "vtt" else "srt"
            return SubFile(t, format).also { if (SubText.cues(it).isEmpty()) throw SubError("that file is not a subtitle the player can read") }
        }
        val found = ArrayList<Triple<Int, Int, SubFile>>()       // episode match, format rank, file
        ZipInputStream(ByteArrayInputStream(data)).use { z ->
            var seen = 0
            while (seen++ < 500) {
                val e = z.nextEntry ?: break
                val name = e.name.substringAfterLast('/'); val ext = name.substringAfterLast('.', "").lowercase()
                val rank = FORMATS.indexOf(ext)
                if (e.isDirectory || rank < 0 || name.startsWith(".")) continue
                val match = if (q.isEpisode) episodeMatch(name, q.season, q.episode) else 0
                if (match < 0) continue
                val bytes = readCapped(z) ?: continue
                val f = SubFile(SubText.decode(bytes, language), if (ext == "ssa") "ass" else ext)
                if (SubText.cues(f).isNotEmpty()) found.add(Triple(match, rank, f))
            }
        }
        // a season pack with several unnamed files: better to say so than to show the wrong episode
        if (q.isEpisode && seasonPack && found.none { it.first == 1 }) throw SubError("that season pack has no file for this episode")
        return found.sortedWith(compareByDescending<Triple<Int, Int, SubFile>> { it.first }.thenBy { it.second }).firstOrNull()?.third
            ?: throw SubError("no readable subtitle in that download")
    }
}

/** A response: HTTP status and body. */
class SubReply(val status: Int, val body: ByteArray)

class SubDl(private val key: String, private val http: (String) -> SubReply = ::subHttp) {
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun get(url: String): SubReply {
        if (key.isBlank()) throw SubError("add your free SubDL API key in Settings first")
        val r = http(url)
        if (r.status == 200) return r
        val code = try { JSONObject(String(r.body, Charsets.UTF_8)).optString("error") } catch (e: Exception) { "" }
        throw SubError(when {
            code.contains("limit") && code != "rate_limit" -> "SubDL's daily limit for your key is used up"
            r.status == 401 || r.status == 403 || code == "not_authorized" -> "SubDL rejected the API key – check it in Settings"
            r.status == 429 -> "SubDL is busy – try again in a minute"
            r.status == 404 -> "SubDL no longer has that file"
            else -> "SubDL answered with an error (HTTP ${r.status})"
        })
    }

    /** By TMDB id when the provider gives one; by name (and year) otherwise or when the id finds nothing. */
    fun search(q: SubQuery, languages: List<String>): List<SubResult> {
        val ways = ArrayList<Pair<String, String>>()
        if ((q.tmdb.toLongOrNull() ?: 0L) > 0) ways.add("tmdb_id" to q.tmdb)
        if (q.title.isNotBlank()) ways.add("film_name" to q.title.take(255))
        for ((name, value) in ways) {
            var url = "https://api.subdl.com/api/v1/subtitles?api_key=${enc(key)}&$name=${enc(value)}&type=${if (q.isEpisode) "tv" else "movie"}" +
                "&languages=${enc(languages.joinToString(","))}&subs_per_page=30&releases=1"
            if (q.isEpisode) url += "&season_number=${q.season}&episode_number=${q.episode}&unpack=1"
            val body = String(get(url).body, Charsets.UTF_8)
            val o = try { JSONObject(body) } catch (e: Exception) { throw SubError("SubDL sent an unreadable answer") }
            if (!o.optBoolean("status")) {
                if (o.optString("error").contains("find", true)) continue
                throw SubError("SubDL could not run the search")
            }
            // a name can match a different film of another year: only trust it when the year is right
            if (name == "film_name") {
                val want = q.year.toIntOrNull(); val got = o.optJSONArray("results")?.optJSONObject(0)?.optInt("year", 0) ?: 0
                if (!q.isEpisode && want != null && got > 0 && Math.abs(want - got) > 1) continue
            }
            val res = results(o, q, languages)
            if (res.isNotEmpty()) return res
        }
        return emptyList()
    }

    private fun results(o: JSONObject, q: SubQuery, languages: List<String>): List<SubResult> {
        val a = o.optJSONArray("subtitles") ?: return emptyList()
        val out = ArrayList<SubResult>()
        for (i in 0 until a.length()) {
            val s = a.optJSONObject(i) ?: continue
            val lang = s.optString("language").ifEmpty { s.optString("lang") }.uppercase().replace('-', '_')
            if (lang !in languages) continue
            var release = s.optString("release_name").ifEmpty { s.optString("name") }
            var path = s.optString("url"); var pack = s.optBoolean("full_season")
            val files = s.optJSONArray("unpack_files")
            if (q.isEpisode && files != null) for (j in 0 until files.length()) {
                val f = files.optJSONObject(j) ?: continue
                if (f.optInt("episode") != q.episode || (f.optInt("season") != 0 && f.optInt("season") != q.season)) continue
                path = f.optString("url"); release = f.optString("release_name").ifEmpty { f.optString("name") }; pack = false
                break
            }
            if (path.isEmpty() || (q.isEpisode && SubArchive.episodeMatch(release, q.season, q.episode) < 0)) continue
            out.add(SubResult(lang, release, path, s.optBoolean("hi"), pack))
        }
        return out.sortedWith(compareBy({ languages.indexOf(it.language) }, { it.seasonPack }, { it.hearingImpaired }))
    }

    fun download(r: SubResult, q: SubQuery): SubFile {
        val path = r.path.substringBefore('?')
        if (!path.startsWith("/subtitle/") || path.contains("..")) throw SubError("unexpected download address")
        return SubArchive.pick(get("https://dl.subdl.com$path?api_key=${enc(key)}").body, q, r.language, r.seasonPack)
    }
}

/** Real transport. Addresses carry the API key, so no error message may ever include one. */
fun subHttp(url: String): SubReply {
    try {
        var at = URL(url)
        for (hop in 0..3) {
            if (at.protocol != "https" || !(at.host == "subdl.com" || at.host.endsWith(".subdl.com"))) throw SubError("SubDL redirected somewhere else")
            val c = at.openConnection() as HttpURLConnection
            c.connectTimeout = 10000; c.readTimeout = 20000; c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "HA-IPTV")
            try {
                val status = c.responseCode
                if (status in 301..308) { at = URL(at, c.getHeaderField("Location") ?: ""); continue }
                val stream = if (status < 400) c.inputStream else c.errorStream
                val out = ByteArrayOutputStream(); val buf = ByteArray(32 * 1024)
                stream?.use { s -> while (true) { val n = s.read(buf); if (n < 0) break; out.write(buf, 0, n); if (out.size() > 16 * 1024 * 1024) throw SubError("SubDL's answer is too large") } }
                return SubReply(status, out.toByteArray())
            } finally { c.disconnect() }
        }
        throw SubError("too many redirects")
    } catch (e: SubError) { throw e }
    catch (e: Exception) { throw SubError("cannot reach SubDL (${e.javaClass.simpleName})") }
}
