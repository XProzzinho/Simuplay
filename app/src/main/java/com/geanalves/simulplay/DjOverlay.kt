package com.geanalves.simulplay

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.util.Locale

/**
 * DJ da Festa na TV: quando começa uma música, o bonequinho aparece embaixo,
 * fala qual música é e qual vem depois, e abaixa o som enquanto fala.
 */
class DjOverlay(ctx: Context, private val onDuck: (Boolean) -> Unit) : FrameLayout(ctx) {
    private val d = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()
    private val ui = Handler(Looper.getMainLooper())

    private val mascot = DjMascotView(ctx)
    private val nowText = TextView(ctx).apply {
        textSize = 22f; setTextColor(Color.parseColor("#0F172A")); typeface = Typeface.DEFAULT_BOLD; maxLines = 2
    }
    private val byText = TextView(ctx).apply { textSize = 15f; setTextColor(Color.parseColor("#2563EB")); typeface = Typeface.DEFAULT_BOLD }
    private val nextText = TextView(ctx).apply { textSize = 16f; setTextColor(Color.parseColor("#475569")); maxLines = 1 }
    private val card = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = GradientDrawable().apply {
            setColor(Color.argb(246, 255, 255, 255)); cornerRadius = 34f * d
            setStroke((2 * d).toInt(), Color.parseColor("#BFDBFE"))
        }
        elevation = 12 * d
        setPadding(dp(10), dp(8), dp(28), dp(8))
    }

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var player: MediaPlayer? = null
    private var seq = 0

    init {
        card.addView(mascot, LinearLayout.LayoutParams(dp(120), dp(120)))
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(6), 0, 0, 0) }
        col.addView(TextView(ctx).apply {
            text = "🎧  DJ da Festa"; textSize = 14f; setTextColor(Color.parseColor("#0891B2")); typeface = Typeface.DEFAULT_BOLD
        })
        col.addView(nowText); col.addView(byText); col.addView(nextText)
        card.addView(col, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(card, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(36); leftMargin = dp(120); rightMargin = dp(430)
        })
        visibility = View.GONE
        isFocusable = false
        tts = TextToSpeech(ctx.applicationContext) { st ->
            ttsReady = st == TextToSpeech.SUCCESS
            tts?.language = Locale("pt", "BR")
            tts?.setPitch(1.1f)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { ui.post { if (id == "dj$seq") done() } }
                @Deprecated("Deprecated in Java") override fun onError(id: String?) { ui.post { if (id == "dj$seq") done() } }
            })
        }
    }

    /** mensagem "dj" do celular; [host] é o endereço do celular (pra baixar o áudio da ElevenLabs) */
    fun play(j: JSONObject, host: String?, port: Int) {
        val say = j.optString("say")
        if (say.isBlank()) return
        stopVoice()
        val my = ++seq
        nowText.text = j.optString("now")
        val by = j.optString("by")
        byText.text = if (by.isNotBlank()) "pedido de $by" else ""
        byText.visibility = if (by.isNotBlank()) View.VISIBLE else View.GONE
        val next = j.optString("next")
        nextText.text = if (next.isNotBlank()) "Depois: $next" else ""
        nextText.visibility = if (next.isNotBlank()) View.VISIBLE else View.GONE
        visibility = View.VISIBLE
        alpha = 0f; animate().alpha(1f).setDuration(250).start()
        mascot.talking = true
        onDuck(true)
        // segurança: some mesmo se a voz não avisar que acabou
        ui.postDelayed({ if (seq == my) done() }, (say.length * 90L).coerceAtLeast(4000) + 6000)

        val audio = j.optString("audio")
        if (audio.isNotBlank() && host != null) {
            try {
                player = MediaPlayer().apply {
                    setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    setDataSource("http://$host:$port$audio")
                    setOnPreparedListener { if (seq == my) it.start() }
                    setOnCompletionListener { if (seq == my) done() }
                    setOnErrorListener { _, _, _ -> if (seq == my) speakLocal(say, my); true }
                    prepareAsync()
                }
                return
            } catch (_: Exception) {}
        }
        speakLocal(say, my)
    }

    private fun speakLocal(say: String, my: Int) {
        if (ttsReady) tts?.speak(say, TextToSpeech.QUEUE_FLUSH, null, "dj$my")
        else ui.postDelayed({ if (seq == my) done() }, (say.length * 70L).coerceAtLeast(2500))
    }

    private fun done() {
        mascot.talking = false
        onDuck(false)
        stopVoice()
        val my = seq
        ui.postDelayed({ if (seq == my) animate().alpha(0f).setDuration(300).withEndAction { if (seq == my) visibility = View.GONE }.start() }, 1800)
    }

    private fun stopVoice() {
        try { player?.release() } catch (_: Exception) {}
        player = null
        try { tts?.stop() } catch (_: Exception) {}
    }

    fun release() {
        stopVoice()
        try { tts?.shutdown() } catch (_: Exception) {}
        tts = null
    }
}
