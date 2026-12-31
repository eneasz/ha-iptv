package pl.home.channeldeck

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.widget.FrameLayout
import androidx.media3.common.text.Cue
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import org.json.JSONObject
import java.io.File

/** A downloaded subtitle in use for one film or episode. `offset` > 0 shows the text later. */
data class ActiveSub(val language: String, val release: String, val format: String, val offset: Long, val cues: List<SubCue>)

/** Keeps what was downloaded, so "Resume" brings the subtitle (and its timing) back without another download. */
class SubStore(ctx: Context) {
    private val dir = File(ctx.filesDir, "subs").apply { mkdirs() }
    private val sp = ctx.getSharedPreferences("subs", Context.MODE_PRIVATE)
    private fun file(id: String) = File(dir, id.filter { it.isLetterOrDigit() || it == '-' } + ".sub")

    fun load(id: String): ActiveSub? {
        val o = try { JSONObject(sp.getString(id, null) ?: return null) } catch (e: Exception) { return null }
        val format = o.optString("format", "srt")
        val cues = try { SubText.cues(SubFile(file(id).readText(), format)) } catch (e: Exception) { return null }
        if (cues.isEmpty() || !o.optBoolean("on", true)) return null
        return ActiveSub(o.optString("language"), o.optString("release"), format, o.optLong("offset"), cues)
    }
    fun save(id: String, f: SubFile, a: ActiveSub) {
        file(id).writeText(f.text)
        put(id, a, true)
        // keep the 60 most recent
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(60)?.forEach { it.delete(); sp.edit().remove(it.name.removeSuffix(".sub")).apply() }
    }
    fun put(id: String, a: ActiveSub, on: Boolean) {
        sp.edit().putString(id, JSONObject().put("language", a.language).put("release", a.release).put("format", a.format).put("offset", a.offset).put("on", on).toString()).apply()
    }
}

/** Draws the downloaded text over the video, so the stream is never reconnected (the account allows one). */
class SubtitleOverlay(ctx: Context, private val position: () -> Long?) : FrameLayout(ctx) {
    private val view = SubtitleView(ctx)
    var active: ActiveSub? = null
        set(v) { field = v; shown = ""; view.setCues(emptyList()); removeCallbacks(tick); if (v != null) post(tick) }
    private var shown = ""
    private val tick = object : Runnable {
        override fun run() {
            val a = active ?: return
            val text = position()?.let { SubText.at(a.cues, it - a.offset) } ?: ""
            if (text != shown) { shown = text; view.setCues(if (text.isEmpty()) emptyList() else listOf(Cue.Builder().setText(text).build())) }
            postDelayed(this, 100)
        }
    }
    init {
        addView(view, LayoutParams(-1, -1))
        view.setStyle(CaptionStyleCompat(Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, Typeface.create("sans-serif-medium", Typeface.NORMAL)))
        view.setFractionalTextSize(0.055f)
        isFocusable = false; isClickable = false
    }
    /** Lift the text clear of the film bar while it is on screen. */
    fun raised(up: Boolean) = view.setBottomPaddingFraction(if (up) 0.36f else 0.07f)
}
