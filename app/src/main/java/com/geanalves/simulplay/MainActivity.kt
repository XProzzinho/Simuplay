package com.geanalves.simulplay

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import android.net.Uri
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import kotlin.math.abs

private val LILAC = Color.parseColor("#2563EB")
private val INK = Color.parseColor("#0F172A")
private val SOFT = Color.parseColor("#64748B")

@SuppressLint("SetJavaScriptEnabled")
private const val YT_TOLERANCE = 450L // diferença (ms) que o YouTube pode ter sem corrigir

class MainActivity : Activity(), Link.Listener {
    private data class State(val id: Int, val playing: Boolean, val pos: Long, val at: Long)

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var link: Link
    private lateinit var player: ExoPlayer
    private lateinit var playerView: PlayerView
    private lateinit var web: YtWebView
    private lateinit var webAlt: YtWebView        // segundo YouTube: usado na passagem de uma música pra outra
    private var playerAlt: ExoPlayer? = null      // segundo player de arquivo, idem

    /** passagem sem pausa: a música antiga vai abaixando enquanto a nova sobe */
    private class Fader(val web: YtWebView?, val exo: ExoPlayer?, val since: Long)
    private var fader: Fader? = null

    /** a TV é a central da festa (sempre ligada, com ou sem o celular) */
    private var solo: TvParty? = null
    /** quem está comandando o que toca agora: a festa da TV (true) ou o celular (false) */
    private var soloDrives = true
    /** relógio: o da própria TV quando é a festa dela, ou o do celular quando ele manda algo */
    private fun clockNow(): Long = if (solo != null && soloDrives) SystemClock.elapsedRealtime() else link.phoneNow()
    private val clockReady: Boolean get() = (solo != null && soloDrives) || link.synced
    /** avisos do player (duração, acabou, erro): pra festa da TV ou pro celular */
    private fun report(j: JSONObject) {
        val s = solo
        if (s != null && soloDrives) { s.onReport(j); return }
        link.send(j)
        if (s != null && j.optString("t") == "ended") s.phoneEnded()
    }

    private fun startSolo() {
        if (solo != null) return
        solo = TvParty(this, myName,
            play = { j -> if (j.optString("t") == "load") soloDrives = true; handle(j, fromTv = true) },
            panel = { j -> if (::party.isInitialized) party.update(j) },
            lockTv = { on -> setLocked(on, true) },
            changed = { solo?.let { if (host != null) link.send(it.info()) } },
            askPhone = { j -> if (host != null) { link.send(j); true } else false },
        ).also { it.locked = { locked }; it.start() }
    }

    private var fadeMs = 5000L
    private var fadeIn = 1f
    private var fadeStartAt = 0L
    private var lastNewSent = 0L   // quando a nova começou a tocar de verdade (0 = ainda carregando)
    private var lastNewVol = -1
    private var lastOldVol = -1

    /** WebView do YouTube que não pausa quando fica escondida (precisa tocar por baixo na passagem) */
    inner class YtWebView : WebView(this@MainActivity) {
        var ready = false
        var pending: String? = null
        var loaded = false
        override fun onWindowVisibilityChanged(visibility: Int) {
            if (visibility != View.GONE) super.onWindowVisibilityChanged(View.VISIBLE)
        }
        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, View.VISIBLE)
        }
    }
    private lateinit var overlay: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var titleText: TextView
    private lateinit var footer: TextView
    private lateinit var audio: AudioReceiver
    private lateinit var caixinha: CaixinhaView
    private lateinit var bt: BtManager

    private var host: String? = null
    private var phoneName = ""
    private var kind = ""            // "media", "youtube" ou ""
    private var currentId = -1
    private var state: State? = null
    @Volatile private var adjMs = 0
    private var reportedDur = false
    private var endedSent = false
    private var seekCooldownUntil = 0L
    // diferença suavizada (a posição do player pula uns milissegundos a cada leitura)
    private var mDiff = 0.0
    private var mDiffInit = false
    private var mCorrecting = false
    private var mNextSpeedAt = 0L
    private var startScheduled = false
    private var lastSpeed = 1f
    @Volatile private var autoSync = true
    private lateinit var nowBar: LinearLayout
    private lateinit var nowFill: View
    private lateinit var nowTime: TextView
    private lateinit var pauseOverlay: LinearLayout
    private lateinit var pauseTitle: TextView
    private lateinit var startToast: LinearLayout
    private lateinit var startToastText: TextView
    private var lastTitle = ""
    private var ytId = ""
    private var tickN = 0
    private var wasPlaying = false
    private var hasVideo = false

    // estado do YouTube vindo da página
    private var ytState = -1
    private var ytPos = 0L
    private var ytPosAt = 0L
    private var ytDur = 0L
    // sincronia suave do YouTube (acelera/desacelera em vez de pular)
    private var ytRates = listOf(1.0)
    private var ytRate = 1.0
    private var ytRateUntil = 0L
    private var ytPlayingSince = 0L
    private var ytLastStamp = 0L
    private val ytDiffs = ArrayDeque<Long>()
    private var ytCorrectAfter = 0L
    private var ytPrimed = false
    private var ytHoldUntil = 0L

    private val prefs by lazy { getSharedPreferences("simulplay", MODE_PRIVATE) }

    // ------------------------------------------------------------------ modo só música (☰ no controle)
    /** sem vídeo na tela: o YouTube toca num cantinho minúsculo escondido (ele baixa a qualidade mais baixa)
     *  e o vídeo dos arquivos nem é decodificado. Na tela fica só a capa e o nome da música. */
    private var musicMode = false
    private lateinit var musicView: FrameLayout
    private lateinit var musicCover: ImageView
    private lateinit var musicTitle: TextView
    private var musicCoverId = ""
    private fun px(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun webLp() = if (musicMode) FrameLayout.LayoutParams(px(356), px(200), Gravity.TOP or Gravity.START) // o YouTube exige no mínimo 200 de altura
        else FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)

    private fun setMusicMode(on: Boolean) {
        musicMode = on
        prefs.edit().putBoolean("music_mode", on).apply()
        if (::web.isInitialized) { web.layoutParams = webLp(); webAlt.layoutParams = webLp() }
        for (p in listOfNotNull(player, playerAlt)) p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, on).build()
        updateMusicView()
    }

    private fun updateMusicView() {
        if (!::musicView.isInitialized) return
        val show = musicMode && !mirrorOn && (kind == "youtube" || (kind == "media" && hasVideo))
        musicView.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        musicTitle.text = lastTitle.ifBlank { "Tocando…" }
        val id = if (kind == "youtube") ytId else ""
        if (id != musicCoverId) {
            musicCoverId = id
            musicCover.setImageResource(R.drawable.logo)
            if (id.isNotEmpty()) Thread {
                try {
                    val b = java.net.URL("https://i.ytimg.com/vi/$id/hqdefault.jpg").openStream().use { android.graphics.BitmapFactory.decodeStream(it) }
                    ui.post { if (musicCoverId == id && b != null) musicCover.setImageBitmap(b) }
                } catch (_: Exception) {}
            }.start()
        }
    }
    private val myName: String get() = prefs.getString("name", null)?.takeIf { it.isNotBlank() }
        ?: (try { Settings.Global.getString(contentResolver, "device_name") } catch (_: Exception) { null })
        ?: "${Build.MANUFACTURER} ${Build.MODEL}"
    private var volume = 1f
    private var muted = false
    private var duck = 1f
    private lateinit var osd: TextView
    private lateinit var party: PartyPanel
    // espelhar a tela do celular
    private lateinit var mirrorBox: FrameLayout
    private lateinit var mirrorView: android.view.SurfaceView
    private lateinit var mirror: MirrorReceiver
    private var mirrorOn = false
    private var mirrorSurfaceReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildUi())
        hideSystemBars()

        player = makePlayer()
        playerView.player = player

        audio = AudioReceiver({ link.offset }, { adjMs })
        mirror = MirrorReceiver({ link.offset }, { adjMs })
        link = Link(this, myName, this)
        bt = BtManager(this) { link.send(it) }
        bt.start()
        link.start()
        // a festa fica no celular: a TV só recebe e passa o vídeo (TvParty desligado, era pesado demais)
        ui.post(tick)
        Updater.listener = { refreshUpdate() }
        ui.post(updateCheck)
    }

    override fun onDestroy() {
        solo?.stop(); solo = null
        ui.removeCallbacks(tick)
        ui.removeCallbacks(updateCheck)
        mirror.stop()
        bt.stop()
        Updater.listener = null
        link.stop()
        audio.stop()
        player.release()
        web.destroy()
        webAlt.destroy()
        playerAlt?.release()
        super.onDestroy()
    }

    private fun hideSystemBars() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    // ------------------------------------------------------------------ tela

    private fun buildUi(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        playerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShutterBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        root.addView(playerView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        web = makeYtWeb()
        webAlt = makeYtWeb()
        musicMode = prefs.getBoolean("music_mode", false)
        root.addView(webAlt, webLp())
        root.addView(web, webLp())

        // tela do modo só música: capa, nome e como voltar pro vídeo (cobre o player escondido)
        musicView = FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#2E1065"), Color.parseColor("#1E1B4B"), Color.parseColor("#0B0618")))
            visibility = View.GONE
        }
        val mcol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        musicCover = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            background = GradientDrawable().apply { setColor(Color.parseColor("#4C1D95")); cornerRadius = px(22).toFloat() }
            elevation = px(16).toFloat()
        }
        mcol.addView(musicCover, LinearLayout.LayoutParams(px(400), px(225)))
        musicTitle = TextView(this).apply {
            textSize = 28f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(px(40), px(24), px(40), 0)
        }
        mcol.addView(musicTitle, LinearLayout.LayoutParams(px(760), LinearLayout.LayoutParams.WRAP_CONTENT))
        mcol.addView(TextView(this).apply {
            text = "🎵  Modo só música  ·  aperte ☰ no controle pra ver o vídeo"
            textSize = 15f; setTextColor(Color.parseColor("#C4B5FD")); gravity = Gravity.CENTER; setPadding(0, px(12), 0, 0)
        })
        musicView.addView(mcol, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(musicView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.WHITE, Color.parseColor("#F1F6FD"), Color.parseColor("#E3EDFB")),
            )
        }
        overlay.addView(ImageView(this).apply { setImageResource(R.drawable.logo) }, LinearLayout.LayoutParams(dp(130), dp(130)))
        val brand = android.text.SpannableStringBuilder("BeatTV").apply {
            setSpan(android.text.style.ForegroundColorSpan(LILAC), 4, 6, 0)
        }
        overlay.addView(TextView(this).apply {
            text = brand; textSize = 56f; setTextColor(INK)
            typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        })
        overlay.addView(TextView(this).apply {
            text = "Receba a transmissão em sua TV"; textSize = 22f
            setTextColor(SOFT); gravity = Gravity.CENTER
        })
        statusText = TextView(this).apply {
            textSize = 20f; gravity = Gravity.CENTER
            setPadding(dp(28), dp(12), dp(28), dp(12))
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, e: Int) {}
                override fun onTextChanged(a: CharSequence?, b: Int, c: Int, e: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) { paintStatus() }
            })
        }
        overlay.addView(statusText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(28) })
        titleText = TextView(this).apply {
            textSize = 28f; setTextColor(INK); gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(60), dp(24), dp(60), 0); maxLines = 2
        }
        overlay.addView(titleText)
        nowBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val track = FrameLayout(this).apply {
            background = GradientDrawable().apply { setColor(Color.parseColor("#DBEAFE")); cornerRadius = dp(3).toFloat() }
        }
        nowFill = View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#06B6D4"), Color.parseColor("#2563EB"))).apply { cornerRadius = dp(3).toFloat() }
        }
        track.addView(nowFill, FrameLayout.LayoutParams(0, MATCH_PARENT))
        nowBar.addView(track, LinearLayout.LayoutParams(dp(520), dp(6)))
        nowTime = TextView(this).apply {
            textSize = 16f; setTextColor(Color.parseColor("#475569")); gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }
        nowBar.addView(nowTime, LinearLayout.LayoutParams(dp(520), WRAP_CONTENT))
        overlay.addView(nowBar, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(18) })
        val tag = android.text.SpannableStringBuilder("Conecte • Transmita • Aproveite").apply {
            setSpan(android.text.style.ForegroundColorSpan(LILAC), 10, length, 0)
        }
        overlay.addView(TextView(this).apply {
            text = tag; textSize = 18f; setTextColor(INK); typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(30), 0, 0); gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        // tela inicial animada (ensina a pedir música): fica por cima da tela roxa, por baixo da festa
        root.addView(homeHolder, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        footer = TextView(this).apply {
            textSize = 15f; setTextColor(SOFT); setPadding(dp(24), dp(14), dp(24), dp(14))
        }
        root.addView(footer, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))

        // tela do modo caixinha (som do celular)
        caixinha = CaixinhaView(this) { if (::audio.isInitialized) audio.bands else FloatArray(16) }
        root.addView(caixinha, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // tela do celular espelhada
        mirrorBox = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); visibility = View.GONE }
        mirrorView = android.view.SurfaceView(this)
        mirrorView.holder.addCallback(object : android.view.SurfaceHolder.Callback {
            override fun surfaceCreated(h: android.view.SurfaceHolder) { mirrorSurfaceReady = true; startMirrorIfReady() }
            override fun surfaceChanged(h: android.view.SurfaceHolder, f: Int, w: Int, hh: Int) {}
            override fun surfaceDestroyed(h: android.view.SurfaceHolder) { mirrorSurfaceReady = false; if (::mirror.isInitialized) mirror.stop() }
        })
        mirrorBox.addView(mirrorView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        root.addView(mirrorBox, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // aviso de pausa por cima do vídeo
        pauseOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(170, 255, 255, 255))
            visibility = View.GONE
        }
        val pauseCircle = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(Color.WHITE); setStroke(dp(2), Color.parseColor("#2563EB"))
            }
        }
        pauseCircle.addView(ImageView(this).apply {
            setImageDrawable(PauseBars(Color.parseColor("#2563EB")))
        }, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER))
        pauseOverlay.addView(pauseCircle, LinearLayout.LayoutParams(dp(120), dp(120)))
        pauseOverlay.addView(TextView(this).apply {
            text = "Pausado"; textSize = 26f; setTextColor(INK); typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; setPadding(0, dp(18), 0, dp(4))
        })
        pauseTitle = TextView(this).apply {
            textSize = 18f; setTextColor(Color.parseColor("#475569")); gravity = Gravity.CENTER; maxLines = 1
            setPadding(dp(60), 0, dp(60), 0)
        }
        pauseOverlay.addView(pauseTitle)
        root.addView(pauseOverlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // nome do vídeo quando começa
        startToast = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.argb(240, 255, 255, 255)); cornerRadius = dp(22).toFloat(); setStroke(dp(1), Color.parseColor("#DCE6F5"))
            }
            setPadding(dp(10), dp(8), dp(22), dp(8))
            alpha = 0f
        }
        startToast.addView(ImageView(this).apply { setImageResource(R.drawable.logo) }, LinearLayout.LayoutParams(dp(36), dp(36)))
        startToastText = TextView(this).apply {
            textSize = 17f; setTextColor(INK); typeface = Typeface.DEFAULT_BOLD; maxLines = 1
            setPadding(dp(12), 0, 0, 0)
        }
        startToast.addView(startToastText)
        root.addView(startToast, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            topMargin = dp(24); leftMargin = dp(24)
        })

        // modo festa: fila no canto do vídeo
        party = PartyPanel(this)
        party.onHomeData = { pushHome() }
        root.addView(party, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))


        // aviso rápido (volume, controle remoto)
        osd = TextView(this).apply {
            textSize = 20f; setTextColor(INK); typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.argb(242, 255, 255, 255)); cornerRadius = dp(26).toFloat(); setStroke(dp(1), Color.parseColor("#DCE6F5"))
            }
            setPadding(dp(26), dp(12), dp(26), dp(12))
            alpha = 0f
        }
        root.addView(osd, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(28)
        })

        // barrinha de atualização (canto de cima)
        updateBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.WHITE); cornerRadius = dp(18).toFloat()
                setStroke(dp(2), Color.parseColor("#2563EB"))
            }
            setPadding(dp(20), dp(10), dp(10), dp(10))
            visibility = View.GONE
        }
        updateText = TextView(this).apply { textSize = 17f; setTextColor(INK); setPadding(0, 0, dp(16), 0) }
        updateBar.addView(updateText)
        updateBtn = android.widget.Button(this).apply {
            textSize = 17f; isAllCaps = false; setTextColor(Color.WHITE)
            stateListAnimator = null
            val normal = GradientDrawable().apply { setColor(Color.parseColor("#2563EB")); cornerRadius = dp(22).toFloat() }
            val focused = GradientDrawable().apply {
                setColor(Color.parseColor("#1D4ED8")); cornerRadius = dp(22).toFloat(); setStroke(dp(3), INK)
            }
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), focused)
                addState(intArrayOf(), normal)
            }
            setPadding(dp(22), dp(8), dp(22), dp(8))
            setOnClickListener { onUpdateClick() }
        }
        updateBar.addView(updateBtn)
        root.addView(updateBar, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
            bottomMargin = dp(20); rightMargin = dp(20)
        })
        return root
    }

    /** cartão "tocando agora", aviso de pausa e nome do vídeo ao começar */
    private fun updateNowUi() {
        if (::party.isInitialized) party.setVideo(kind == "youtube" || (kind == "media" && hasVideo) || mirrorOn)
        val s = state
        val showingVideo = (kind == "media" && hasVideo) || kind == "youtube"
        val playingNow = s?.playing == true && clockNow() - adjMs >= (s?.at ?: 0)
        // pausa por cima do vídeo
        val paused = showingVideo && s != null && !s.playing
        // sem aviso de "pausado" na tela: o vídeo só fica parado
        pauseOverlay.visibility = View.GONE
        if (paused) pauseTitle.text = lastTitle
        // só áudio: barrinha de progresso
        val audioOnly = kind == "media" && !hasVideo && s != null
        nowBar.visibility = if (audioOnly) View.VISIBLE else View.GONE
        if (audioOnly) {
            val dur = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
            val pos = player.currentPosition
            val w = resources.displayMetrics.density * 520
            nowFill.layoutParams = nowFill.layoutParams.apply { width = if (dur > 0) (w * pos / dur).toInt() else 0 }
            nowTime.text = if (dur > 0) "${fmt(pos)}  /  ${fmt(dur)}" else fmt(pos)
            if (!s!!.playing) statusText.text = "Pausado"
            else if (statusText.text.startsWith("Pausado")) statusText.text = "Tocando junto com $phoneName"
        }
        // nome do vídeo quando começa a tocar
        if (playingNow && !wasPlaying && showingVideo && lastTitle.isNotBlank()) {
            startToastText.text = "▶  " + lastTitle
            startToast.animate().cancel()
            startToast.animate().alpha(1f).setDuration(300).withEndAction {
                startToast.animate().alpha(0f).setStartDelay(3500).setDuration(600).start()
            }.start()
        }
        wasPlaying = playingNow
    }

    private fun setMirror(on: Boolean, w: Int, h: Int, delay: Int) {
        mirror.delayMs = delay
        if (!on) {
            if (!mirrorOn) return
            mirrorOn = false
            mirror.stop()
            mirrorBox.visibility = View.GONE
            if (audio.isRunning()) caixinha.show(phoneName)
            updateHome(); return
        }
        stopMedia()
        caixinha.hide()
        if (w > 0) { mirror.width = w; mirror.height = h }
        fitMirror()
        if (mirrorOn) return // já mostrando: a imagem nova chega sozinha
        mirrorOn = true
        mirrorBox.visibility = View.VISIBLE
        startMirrorIfReady()
        updateHome()
    }

    /** encaixa a imagem do celular na tela da TV sem esticar */
    private fun fitMirror() {
        val sw = resources.displayMetrics.widthPixels.toFloat(); val sh = resources.displayMetrics.heightPixels.toFloat()
        val k = minOf(sw / mirror.width, sh / mirror.height)
        mirrorView.layoutParams = FrameLayout.LayoutParams((mirror.width * k).toInt(), (mirror.height * k).toInt(), Gravity.CENTER)
    }

    private fun startMirrorIfReady() {
        val h = host ?: return
        if (mirrorOn && mirrorSurfaceReady) mirror.start(h, mirrorView.holder.surface)
    }

    private fun showOsd(text: String) {
        osd.text = text
        osd.animate().cancel()
        osd.animate().alpha(1f).setDuration(150).withEndAction {
            osd.animate().alpha(0f).setStartDelay(1400).setDuration(400).start()
        }.start()
    }

    private fun makeYtWeb(): YtWebView = YtWebView().apply {
        val me = this
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        setBackgroundColor(Color.BLACK)
        webChromeClient = WebChromeClient()
        webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                me.ready = true
                if (me === web) evaluateJavascript("volume(${(volume * fadeIn * 100).toInt()}, $muted)", null)
                me.pending?.let { evaluateJavascript("load('$it')", null) }
                me.pending = null
            }
        }
        addJavascriptInterface(YtBridge(me), "Android")
        isFocusable = false
        visibility = View.GONE
    }

    private fun makePlayer(): ExoPlayer {
        // guarda mais vídeo/música carregado antes de tocar e depois de uma travada (menos travadinhas)
        val load = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(30_000, 90_000, 2_500, 5_000)
            .build()
        val p = ExoPlayer.Builder(this).setLoadControl(load).build()
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, musicMode)
            .setPreferredTextLanguage("pt")
            .setPreferredAudioLanguages("pt", "por")
            .build()
        p.setAudioAttributes(
            androidx.media3.common.AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
            false,
        )
        p.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (p !== player) return
                hasVideo = videoSize.width > 0
                updateOverlay()
            }
            override fun onPlayerError(error: PlaybackException) {
                if (p !== player) return
                // detalhe do erro (ex.: 403 = o servidor recusou a TV)
                var http = 0
                var c: Throwable? = error.cause
                while (c != null) {
                    if (c is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) { http = c.responseCode; break }
                    c = c.cause
                }
                report(JSONObject().put("t", "error").put("id", currentId).put("code", error.errorCode)
                    .put("http", http).put("name", error.errorCodeName)
                    .put("msg", "não consegui tocar (${error.errorCodeName}${if (http > 0) " $http" else ""})"))
                statusText.text = "Não consegui abrir esse vídeo" +
                    (if (http > 0) " (o servidor respondeu $http)" else " (${error.errorCodeName})")
            }
        })
        return p
    }

    // ------------------------------------------------------------------ passagem (crossfade)

    /** começa a passagem: o player que estava tocando vira o "antigo" e um novo assume */
    private fun beginFade(ms: Long) {
        endFade()
        val playingNow = state?.playing == true
        if (!playingNow || ms <= 0) return
        when (kind) {
            "youtube" -> {
                val old = web
                web = webAlt; webAlt = old
                // sem transparência (em muitas TVs o vídeo fica preto): a nova fica por cima,
                // escondida até começar; a antiga continua visível por baixo
                (web.parent as? android.view.ViewGroup)?.let { root ->
                    root.removeView(web)
                    root.addView(web, root.indexOfChild(old) + 1, webLp())
                }
                web.visibility = View.INVISIBLE
                fader = Fader(old, null, SystemClock.elapsedRealtime())
            }
            "media" -> {
                val old = player
                player = playerAlt ?: makePlayer()
                playerAlt = old
                playerView.player = player
                fader = Fader(null, old, SystemClock.elapsedRealtime())
            }
            else -> return
        }
        fadeMs = ms
        fadeIn = 0f; lastNewVol = -1; lastOldVol = -1; fadeStartAt = 0L
        kind = "" // o stopMedia não mexe no antigo (ele continua tocando e abaixando)
    }

    private fun endFade() {
        val f = fader ?: return
        fader = null
        f.exo?.let { it.stop(); it.clearMediaItems(); if (it === playerAlt) { it.release(); playerAlt = null } }
        f.web?.let {
            // para o vídeo antigo mas deixa o player aberto: na próxima passagem ele já está pronto
            it.evaluateJavascript("stopVideo()", null)
            it.visibility = View.GONE
        }
        fadeIn = 1f
        updateOverlay()
        applyVolume()
    }

    private fun fadeTick() {
        val f = fader ?: return
        val now = SystemClock.elapsedRealtime()
        // a passagem só começa quando a música nova está tocando de verdade:
        // até lá a antiga continua no volume normal e na tela (sem tela preta nem pausa)
        val newPlaying = when (kind) {
            "youtube" -> ytState == 1
            "media" -> player.isPlaying
            else -> false
        }
        if (newPlaying && fadeStartAt == 0L) fadeStartAt = now
        val t = if (fadeStartAt > 0) ((now - fadeStartAt).toFloat() / fadeMs).coerceIn(0f, 1f) else 0f
        fadeIn = t * t
        val base = if (muted) 0f else volume * duck
        // curva pro ouvido: a nova começa bem baixinho e vai subindo devagar (sem pular de uma vez)
        val oldV = (base * (1f - t) * 100).toInt()
        val newV = (base * t * t * 100).toInt()
        if (oldV != lastOldVol) {
            lastOldVol = oldV
            f.exo?.volume = oldV / 100f
            f.web?.evaluateJavascript("volume($oldV, false)", null)
        }
        // reenvia de tempo em tempo: o YouTube às vezes volta o volume cheio sozinho quando começa
        if (newV != lastNewVol || now - lastNewSent > 300) {
            lastNewVol = newV; lastNewSent = now
            player.volume = newV / 100f
            if (kind == "youtube") web.evaluateJavascript("volume($newV, $muted)", null)
        }
        // o clipe novo aparece por cima só quando já está passando
        if (kind == "youtube" && fadeStartAt > 0 && web.visibility != View.VISIBLE) web.visibility = View.VISIBLE
        if (t >= 1f || now - f.since > fadeMs + 25_000) endFade()
    }

    private fun applyVolume() {
        val v = if (muted) 0f else volume * duck
        player.volume = v * fadeIn
        audio.volume = v
        if (::web.isInitialized) web.evaluateJavascript("volume(${(volume * duck * fadeIn * 100).toInt()}, $muted)", null)
    }

    /** controle remoto da TV: manda o comando pro celular, que comanda todas as TVs juntas */
    // ------------------------------------------------------------------ TV travada

    /** TV travada: ninguém mexe pelo controle nem pelo toque (o dono destrava pelo celular ou com o código secreto) */
    private var locked: Boolean
        get() = prefs.getBoolean("locked", false)
        set(v) { prefs.edit().putBoolean("locked", v).apply() }
    private val unlockCode = listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)
    private var unlockStep = 0
    private var lockOsdAt = 0L

    private fun setLocked(on: Boolean, tellPhone: Boolean) {
        if (on == locked) return
        locked = on
        unlockStep = 0
        showOsd(if (on) "🔒  TV travada" else "🔓  TV destravada")
        if (tellPhone && host != null) link.send(JSONObject().put("t", "lockstate").put("on", on))
    }

    /** travada: só o código secreto (⬆⬆⬇⬇⬅➡⬅➡) funciona */
    private fun lockedKey(e: KeyEvent): Boolean {
        if (e.action != KeyEvent.ACTION_DOWN || e.repeatCount > 0) return true
        unlockStep = if (e.keyCode == unlockCode[unlockStep]) unlockStep + 1
            else if (e.keyCode == unlockCode[0]) 1 else 0
        if (unlockStep == unlockCode.size) { setLocked(false, true); return true }
        val now = SystemClock.elapsedRealtime()
        if (now - lockOsdAt > 2500) { lockOsdAt = now; showOsd("🔒  TV travada pelo dono da festa") }
        return true
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean = if (locked) true else super.dispatchTouchEvent(ev)
    override fun dispatchGenericMotionEvent(ev: android.view.MotionEvent): Boolean = if (locked) true else super.dispatchGenericMotionEvent(ev)
    override fun dispatchTrackballEvent(ev: android.view.MotionEvent): Boolean = if (locked) true else super.dispatchTrackballEvent(ev)

    /** apertaram o botão de início: travada, o app volta sozinho pra tela */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (locked) ui.postDelayed({ bringBack() }, 700)
    }

    override fun onStop() {
        super.onStop()
        if (locked && !isFinishing) { ui.postDelayed({ bringBack() }, 1200); return }
        // fechou o app (voltar ou botão de início): para tudo, a música também, e fecha de vez
        if (!isFinishing) {
            try { web.evaluateJavascript("stopVideo()", null); webAlt.evaluateJavascript("stopVideo()", null) } catch (_: Exception) {}
            try { web.onPause(); webAlt.onPause() } catch (_: Exception) {}
            try { player.stop(); playerAlt?.stop() } catch (_: Exception) {}
            try { audio.stop(); mirror.stop() } catch (_: Exception) {}
            homeWeb?.let { try { it.onPause() } catch (_: Exception) {} }
            finish()
        }
    }

    private fun bringBack() {
        if (!locked) return
        try {
            startActivity(android.content.Intent(this, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        } catch (_: Exception) {}
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (locked) return lockedKey(e)
        if ((e.keyCode == KeyEvent.KEYCODE_MENU || e.keyCode == KeyEvent.KEYCODE_DPAD_UP) && kind != "" &&
            !(updateBar.visibility == View.VISIBLE && updateBtn.hasFocus())) {
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) {
                setMusicMode(!musicMode)
                showOsd(if (musicMode) "🎵  Só música (vídeo escondido)" else "🎬  Vídeo de volta")
            }
            return true
        }
        if (host == null || (kind == "" ) || updateBar.visibility == View.VISIBLE && updateBtn.hasFocus()) return super.dispatchKeyEvent(e)
        val k = when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_HEADSETHOOK -> "toggle"
            KeyEvent.KEYCODE_MEDIA_PLAY -> if (state?.playing == true) "" else "toggle"
            KeyEvent.KEYCODE_MEDIA_PAUSE -> if (state?.playing == true) "toggle" else ""
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> "fwd"
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> "back"
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_CHANNEL_UP -> "next"
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_CHANNEL_DOWN -> "prev"
            else -> null
        } ?: return super.dispatchKeyEvent(e)
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0 && k.isNotEmpty()) {
            val so = solo
            if (so != null) so.onKey(k) else link.send(JSONObject().put("t", "key").put("k", k))
            showOsd(when (k) {
                "toggle" -> if (state?.playing == true) "⏸  Pausar" else "▶  Tocar"
                "fwd" -> "⏩  +10 s"
                "back" -> "⏪  −10 s"
                "next" -> "⏭  Próxima"
                else -> "⏮  Anterior"
            })
        }
        return true
    }

    private fun fmt(ms: Long): String {
        val t = ms / 1000
        return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, (t / 60) % 60, t % 60) else "%d:%02d".format(t / 60, t % 60)
    }

    /** ícone de pausa desenhado (duas barrinhas) */
    private class PauseBars(private val color: Int) : android.graphics.drawable.Drawable() {
        private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
        override fun draw(c: android.graphics.Canvas) {
            val b = bounds; val w = b.width() * 0.26f; val g = b.width() * 0.14f; val r = b.width() * 0.06f
            c.drawRoundRect(b.exactCenterX() - g - w, b.top + b.height() * 0.12f, b.exactCenterX() - g, b.bottom - b.height() * 0.12f, r, r, p)
            c.drawRoundRect(b.exactCenterX() + g, b.top + b.height() * 0.12f, b.exactCenterX() + g + w, b.bottom - b.height() * 0.12f, r, r, p)
        }
        override fun setAlpha(a: Int) { p.alpha = a }
        override fun setColorFilter(cf: android.graphics.ColorFilter?) { p.colorFilter = cf }
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }

    private fun paintStatus() {
        val s = statusText.text?.toString() ?: ""
        val d = resources.displayMetrics.density
        val (bg, stroke, fg) = when {
            s.startsWith("Conectado") || s.startsWith("Tocando") || s.startsWith("Modo") ->
                Triple("#ECFDF3", "#A7F3D0", "#047857")
            s.startsWith("Procurando") || s.startsWith("Carregando") || s.startsWith("Pausado") -> Triple("#EFF6FF", "#BFDBFE", "#1E40AF")
            s.isEmpty() -> Triple("#00000000", "#00000000", "#FFFFFF")
            else -> Triple("#FEF2F2", "#FECACA", "#B91C1C")
        }
        statusText.setTextColor(Color.parseColor(fg))
        statusText.background = GradientDrawable().apply {
            setColor(Color.parseColor(bg)); cornerRadius = 30 * d; setStroke((2 * d).toInt(), Color.parseColor(stroke))
        }
    }

    // ------------------------------------------------------------------ atualização automática

    private lateinit var updateBar: LinearLayout
    private lateinit var updateText: TextView
    private lateinit var updateBtn: android.widget.Button

    private val updateCheck = object : Runnable {
        override fun run() {
            Updater.check(this@MainActivity, force = true, autoDownload = true)
            ui.postDelayed(this, 6 * 60 * 60 * 1000L)
        }
    }

    private fun refreshUpdate() {
        if (Updater.message.isNotEmpty()) Updater.clearMessage()
        val r = Updater.release
        val wasVisible = updateBar.visibility == View.VISIBLE
        when (Updater.stage) {
            Updater.Stage.IDLE -> { updateBar.visibility = View.GONE; return }
            Updater.Stage.AVAILABLE -> { updateText.text = "Nova versão do BeatTV (${r?.version})"; updateBtn.text = "Atualizar"; updateBtn.visibility = View.VISIBLE }
            Updater.Stage.DOWNLOADING -> { updateText.text = "Baixando atualização… ${Updater.percent}%"; updateBtn.visibility = View.GONE }
            Updater.Stage.READY -> {
                updateText.text = "Atualização pronta"
                updateBtn.text = if (Updater.needsPermission(this)) "Liberar e instalar" else "Instalar agora"
                updateBtn.visibility = View.VISIBLE
            }
            Updater.Stage.INSTALLING -> { updateText.text = "Instalando…"; updateBtn.visibility = View.GONE }
            Updater.Stage.ERROR -> { updateText.text = "A atualização falhou"; updateBtn.text = "Tentar de novo"; updateBtn.visibility = View.VISIBLE }
        }
        updateBar.visibility = View.VISIBLE
        // no controle remoto: o botão já fica selecionado, é só apertar OK
        if (updateBtn.visibility == View.VISIBLE && (!wasVisible || !updateBtn.hasFocus())) updateBtn.requestFocus()
    }

    private fun onUpdateClick() {
        if (Updater.needsPermission(this)) { Updater.openPermissionScreen(this); return }
        if (Updater.stage == Updater.Stage.READY) Updater.install(this) else Updater.download(this, thenInstall = true)
    }

    private val homeHolder by lazy { FrameLayout(this) }
    private var homeWeb: WebView? = null

    /** tela inicial animada: aparece sempre que não tem vídeo, espelho nem caixinha */
    private fun updateHome() {
        val show = overlay.visibility == View.VISIBLE && !mirrorOn && !audio.isRunning()
        if (show && homeWeb == null) {
            try {
                val w = WebView(this)
                w.settings.javaScriptEnabled = true
                w.setBackgroundColor(Color.parseColor("#1E1B4B"))
                w.isFocusable = false
                w.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) { pushHome() }
                }
                w.loadUrl("file:///android_asset/inicio.html")
                homeHolder.addView(w, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                homeWeb = w
            } catch (_: Exception) { homeWeb = null } // sem WebView: fica a tela roxa simples
        } else if (!show && homeWeb != null) {
            val w = homeWeb!!
            homeWeb = null
            homeHolder.removeView(w)
            try { w.loadUrl("about:blank"); w.destroy() } catch (_: Exception) {}
        }
        if (homeWeb != null) footer.visibility = View.GONE
        pushHome()
    }

    private fun pushHome() {
        val w = homeWeb ?: return
        val st = statusText.text.toString().substringBefore('\n')
        w.evaluateJavascript(party.homeJs() + "setStatus(${JSONObject.quote("📺 $myName  ·  $st")});", null)
    }

    private fun updateOverlay() {
        val showVideo = (kind == "media" && hasVideo) || (kind == "youtube")
        overlay.visibility = if (showVideo) View.GONE else View.VISIBLE
        footer.visibility = overlay.visibility
        playerView.visibility = if (kind == "media") View.VISIBLE else View.GONE
        web.visibility = if (kind == "youtube" && !(fader != null && fadeStartAt == 0L)) View.VISIBLE else View.INVISIBLE
        val ver = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Exception) { "" }
        footer.text = "TV: $myName  ·  versão $ver"
        if (::party.isInitialized) updateHome()
        updateMusicView()
    }

    // ------------------------------------------------------------------ conexão

    override fun onSearching() {
        statusText.text = "Procurando o BeatPlay no Wi-Fi…\nAbra o BeatPlay no celular (mesma rede)."
        titleText.text = ""
        updateOverlay()
    }

    override fun onConnected(phoneName: String, host: String) {
        this.phoneName = phoneName
        this.host = host
        // conta pro celular que a festa é da TV (QR, senha, ajustes)
        solo?.let { s -> ui.postDelayed({ if (this.host != null) link.send(s.info()) }, 800) }
        statusText.text = "Conectado a $phoneName\nEsperando você mandar algo pelo celular"
        updateOverlay()
        ui.postDelayed({ bt.pushState() }, 600)
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == BtManager.REQ_PERM) bt.onPermissionResult()
    }

    override fun onDisconnected() {
        audio.stop()
        setMirror(false, 0, 0, 300)
        caixinha.hide()
        host = null
        // o que o celular mandou para; a festa da TV continua (ou volta a comandar)
        if (!soloDrives || solo == null) {
            endFade()
            stopMedia()
            solo?.phoneReleased(); soloDrives = solo != null
        }
        if (solo == null) party.update(JSONObject().put("on", false))
    }

    override fun onMessage(j: JSONObject) = handle(j, fromTv = false)

    private fun handle(j: JSONObject, fromTv: Boolean) {
        when (j.optString("t")) {
            "load" -> {
                // o celular mandou algo direto: ele comanda até terminar, depois a festa da TV volta
                if (!fromTv) { soloDrives = false; solo?.phoneTookOver() }
                onLoad(j)
            }
            "state" -> {
                val s = State(j.optInt("id"), j.optBoolean("playing"), j.optLong("pos"), j.optLong("at"))
                if (s.id == currentId) {
                    if (s.playing && (state?.playing != true || state?.at != s.at)) { endedSent = false; seekCooldownUntil = 0; mDiffInit = false; mCorrecting = false }
                    state = s
                }
            }
            "stop" -> {
                if (!soloDrives || solo == null) {
                    endFade()
                    stopMedia()
                    statusText.text = "Conectado a $phoneName\nEsperando você mandar algo pelo celular"
                    solo?.phoneReleased(); soloDrives = solo != null
                }
            }
            "adj" -> adjMs = j.optInt("ms")
            "vol" -> {
                val v = j.optInt("v", 100).coerceIn(0, 100)
                val m = j.optBoolean("mute")
                val changed = volume != v / 100f || muted != m
                volume = v / 100f; muted = m
                applyVolume()
                if (changed && host != null) showOsd(if (m) "🔇  Sem som" else "🔊  Volume $v%")
            }
            "name" -> {
                val n = j.optString("name").trim()
                if (n.isNotBlank()) {
                    prefs.edit().putString("name", n).apply()
                    link.rename(n)
                    updateOverlay()
                    showOsd("Agora esta TV se chama \"$n\"")
                }
            }
            "bt" -> bt.handle(j)
            // apito de calibração pelo microfone do celular (já conta o ajuste atual dessa TV)
            "beep" -> Beeper.beepAt(j.optLong("at") - link.offset + adjMs, j.optDouble("freq", 2000.0), j.optInt("ms", 120))
            "lock" -> setLocked(j.optBoolean("on"), false)
            "cfg" -> {
                if (j.has("lock")) setLocked(j.optBoolean("lock"), false)
                autoSync = j.optBoolean("sync", true)
                if (j.has("boot")) prefs.edit().putBoolean("boot_start", j.optBoolean("boot", true)).apply()
                val q = j.optInt("quality", 0)
                val b = player.trackSelectionParameters.buildUpon()
                    .clearVideoSizeConstraints()
                    .setForceHighestSupportedBitrate(q == 1)
                if (q == 2) b.setMaxVideoSize(854, 480)
                player.trackSelectionParameters = b.build()
            }
            "party" -> if (solo == null) party.update(j) // a festa da TV manda no painel
            "tvpartycfg" -> solo?.applyCfg(j)
            "searchres" -> solo?.onSearchResult(j)
            "mirror" -> setMirror(j.optBoolean("on"), j.optInt("w"), j.optInt("h"), j.optInt("delay", 300))
            "audio" -> {
                val h = host ?: return
                if (j.optBoolean("on")) {
                    stopMedia()
                    audio.start(h, j.optInt("delay", 300))
                    mirror.delayMs = j.optInt("delay", 300)
                    if (!mirrorOn) caixinha.show(phoneName)
                    statusText.text = "Modo caixinha"
                    titleText.text = "Tocando o som do celular de $phoneName"
                } else {
                    audio.stop()
                    caixinha.hide()
                    statusText.text = "Conectado a $phoneName\nEsperando você mandar algo pelo celular"
                    titleText.text = ""
                }
                updateOverlay()
            }
        }
    }

    private fun onLoad(j: JSONObject) {
        val fade = j.optLong("fade", 0)
        // trocar de música no YouTube: o clipe antigo fica na tela até o novo começar de verdade
        // (sem tela preta/branca nem botão de pausa no meio); sem passagem, a troca é rapidinha
        val ytToYt = kind == "youtube" && j.optString("kind") == "youtube" && state?.playing == true
        if (fade > 0) beginFade(fade) else if (ytToYt) beginFade(400) else endFade()
        stopMedia()
        currentId = j.optInt("id")
        state = null
        reportedDur = false
        endedSent = false
        startScheduled = false
        hasVideo = false
        kind = j.optString("kind")
        val title = j.optString("title")
        lastTitle = title
        var url = j.optString("url")
        if (j.optBoolean("local")) url = "http://$host:${Proto.HTTP_PORT}$url"

        statusText.text = "Carregando…"
        titleText.text = if (kind == "youtube") "" else "♪ $title"
        if (kind == "youtube") {
            ytState = -1; ytPos = 0; ytDur = 0
            ytRate = 1.0; ytRateUntil = 0; ytPlayingSince = 0; ytDiffs.clear(); ytCorrectAfter = 0
            if (!web.loaded) {
                val html = assets.open("yt.html").bufferedReader().readText()
                // a "origem" identifica o app pro YouTube (sem isso alguns vídeos não abrem)
                web.loadDataWithBaseURL("https://com.geanalves.simulplay", html, "text/html", "utf-8", null)
                web.loaded = true
            }
            val id = url.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            ytId = id
            ytPrimed = false; ytHoldUntil = 0
            if (web.ready) web.evaluateJavascript("load('$id')", null) else web.pending = id
        } else {
            // cabeçalhos que o site exige (Referer, cookies...)
            val headers = mutableMapOf<String, String>()
            j.optJSONObject("headers")?.let { h -> h.keys().forEach { k -> headers[k] = h.optString(k) } }
            val ua = headers.remove("User-Agent")
            val http = DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15000)
                .setReadTimeoutMs(20000)
                .setDefaultRequestProperties(headers)
            if (ua != null) http.setUserAgent(ua)
            val factory = DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http))

            val b = MediaItem.Builder().setUri(url)
            when (j.optString("mime")) {
                "m3u8" -> b.setMimeType(MimeTypes.APPLICATION_M3U8)
                "mpd" -> b.setMimeType(MimeTypes.APPLICATION_MPD)
            }
            val sub = j.optString("sub")
            if (sub.isNotEmpty()) {
                val subUrl = if (j.optBoolean("subLocal")) "http://$host:${Proto.HTTP_PORT}$sub" else sub
                b.setSubtitleConfigurations(listOf(
                    MediaItem.SubtitleConfiguration.Builder(Uri.parse(subUrl))
                        .setMimeType(j.optString("subMime", MimeTypes.APPLICATION_SUBRIP))
                        .setLanguage("pt")
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                        .build(),
                ))
            }
            player.setMediaSource(factory.createMediaSource(b.build()))
            player.playWhenReady = false
            player.prepare()
        }
        updateOverlay()
    }

    private fun stopMedia() {
        ui.removeCallbacks(startRunnable)
        startScheduled = false
        state = null
        currentId = -1
        if (kind == "media") { player.stop(); player.clearMediaItems() }
        if (kind == "youtube") web.evaluateJavascript("stopVideo()", null)
        kind = ""
        hasVideo = false
        titleText.text = ""
        setSpeed(1f)
        updateOverlay()
    }

    // ------------------------------------------------------------------ sincronia

    private val tick = object : Runnable {
        override fun run() {
            try {
                fadeTick()
                if (kind == "media") syncMedia() else if (kind == "youtube") syncYoutube()
                if (++tickN % 5 == 0) updateNowUi()
            } catch (_: Exception) {}
            ui.postDelayed(this, 50)
        }
    }

    private val startRunnable = Runnable {
        startScheduled = false
        if (kind == "media") player.playWhenReady = true
        if (kind == "youtube") web.evaluateJavascript("play()", null)
    }

    private fun setSpeed(s: Float) {
        if (!::player.isInitialized) return
        if (abs(s - lastSpeed) < 0.004f) return
        lastSpeed = s
        player.playbackParameters = PlaybackParameters(s)
    }

    private fun syncMedia() {
        if (player.playbackState == Player.STATE_READY && !reportedDur && player.duration != C.TIME_UNSET) {
            reportedDur = true
            report(JSONObject().put("t", "info").put("id", currentId).put("dur", player.duration))
            if (!hasVideo) statusText.text = "Tocando junto com $phoneName"
        }
        val s = state ?: return
        if (!clockReady) return
        val phoneNow = clockNow() - adjMs
        val now = SystemClock.elapsedRealtime()

        if (!s.playing) {
            ui.removeCallbacks(startRunnable); startScheduled = false
            if (player.playWhenReady) player.playWhenReady = false
            setSpeed(1f)
            if (abs(player.currentPosition - s.pos) > 250 && now > seekCooldownUntil) {
                player.seekTo(s.pos); seekCooldownUntil = now + 800
            }
            return
        }
        if (phoneNow < s.at) {
            // ainda não é hora: espera parado no ponto certo e começa no milissegundo combinado
            if (player.playWhenReady && !startScheduled) player.playWhenReady = false
            if (abs(player.currentPosition - s.pos) > 80 && now > seekCooldownUntil) {
                player.seekTo(s.pos); seekCooldownUntil = now + 300
            }
            val wait = s.at - phoneNow
            if (wait < 300 && !startScheduled && player.playbackState == Player.STATE_READY) {
                startScheduled = true
                ui.postDelayed(startRunnable, wait)
            }
            return
        }
        if (player.playbackState == Player.STATE_ENDED) {
            if (!endedSent) { endedSent = true; report(JSONObject().put("t", "ended").put("id", currentId)) }
            return
        }
        val target = s.pos + (phoneNow - s.at)
        if (player.duration != C.TIME_UNSET && target > player.duration) return
        if (!player.playWhenReady && !startScheduled) player.playWhenReady = true
        if (player.playbackState != Player.STATE_READY || startScheduled) return

        if (!autoSync) { setSpeed(1f); return }
        val raw = player.currentPosition - target
        if (abs(raw) > 1500) {
            // muito fora (raro): pula uma vez só
            if (now > seekCooldownUntil) {
                setSpeed(1f); mCorrecting = false; mDiffInit = false
                player.seekTo(target + 150)
                seekCooldownUntil = now + 8000
            }
            return
        }
        mDiff = if (mDiffInit) mDiff * 0.92 + raw * 0.08 else raw.toDouble()
        mDiffInit = true
        // muda a velocidade no máximo 2 vezes por segundo e bem pouquinho (até 2%),
        // só quando a diferença passa de 60 ms; para de corrigir abaixo de 15 ms
        if (now < mNextSpeedAt) return
        mNextSpeedAt = now + 500
        val d = mDiff
        if (!mCorrecting && abs(d) > 60) mCorrecting = true
        if (mCorrecting && abs(d) < 15) { mCorrecting = false; setSpeed(1f); return }
        if (mCorrecting) setSpeed((Math.round((1.0 - d / 3000.0) * 200) / 200.0).toFloat().coerceIn(0.98f, 1.02f))
    }

    private fun syncYoutube() {
        if (ytDur > 0 && !reportedDur) {
            reportedDur = true
            report(JSONObject().put("t", "info").put("id", currentId).put("dur", ytDur))
        }
        val s = state ?: return
        if (!clockReady) return
        val phoneNow = clockNow() - adjMs
        val now = SystemClock.elapsedRealtime()
        val est = if (ytState == 1) ytPos + ((now - ytPosAt) * ytRate).toLong() else ytPos

        if (!s.playing) {
            ui.removeCallbacks(startRunnable); startScheduled = false
            if (ytState == 1 || ytState == 3) web.evaluateJavascript("pause()", null)
            ytPlayingSince = 0L; ytRateUntil = 0; setYtRate(1.0)
            if (abs(est - s.pos) > 1000 && now > seekCooldownUntil && ytState != -1) {
                web.evaluateJavascript("seek(${s.pos})", null); seekCooldownUntil = now + 1500
            }
            return
        }
        if (phoneNow < s.at) {
            if (ytState == 1 && !startScheduled) web.evaluateJavascript("pause()", null)
            ytPlayingSince = 0L; ytRateUntil = 0; setYtRate(1.0)
            if (abs(est - s.pos) > 400 && now > seekCooldownUntil && ytState != -1) {
                web.evaluateJavascript("seek(${s.pos})", null); seekCooldownUntil = now + 800
            }
            val wait = s.at - phoneNow
            if (wait < 300 && !startScheduled) {
                startScheduled = true
                ui.postDelayed(startRunnable, wait)
            }
            return
        }
        if (ytState == 0) {
            if (!endedSent) { endedSent = true; report(JSONObject().put("t", "ended").put("id", currentId)) }
            return
        }
        if (startScheduled) return
        val target = s.pos + (phoneNow - s.at)
        if (ytState != 1) {
            if (now < ytHoldUntil) return // pausinha de acerto
            ytPlayingSince = 0L
            // parado sem motivo (não é carregando): volta a tocar; só pula se estiver MUITO longe
            if (ytState != 3 && now > seekCooldownUntil) {
                if (abs(est - target) > 2500) web.evaluateJavascript("seek(${target + 1200}); play()", null)
                else web.evaluateJavascript("play()", null)
                seekCooldownUntil = now + 2500
            }
            return
        }
        if (ytPlayingSince == 0L) { ytPlayingSince = now; ytDiffs.clear() }
        if (!autoSync) return

        // A posição do YouTube anda em "degraus": junta várias medidas e usa a do meio.
        if (ytPosAt != ytLastStamp) {
            ytLastStamp = ytPosAt
            ytDiffs.addLast(est - target)
            while (ytDiffs.size > 20) ytDiffs.removeFirst()
        }
        // Sem acelerar nem frear (era isso que deixava "rápido" e "travando"):
        // deixa tocar liso e só corrige diferença grande, no máximo uma vez a cada 20 s.
        if (now - ytPlayingSince < 5000 || now < ytCorrectAfter || ytDiffs.size < 15) return
        val diff = ytDiffs.sorted()[ytDiffs.size / 2]
        when {
            diff < -YT_TOLERANCE && now > seekCooldownUntil -> {
                // TV atrasada: pula um pouco À FRENTE (o tempo de carregar) e depois espera os outros
                web.evaluateJavascript("seek(${target + 1500})", null)
                seekCooldownUntil = now + 20_000; ytCorrectAfter = now + 8000; ytDiffs.clear()
            }
            diff > YT_TOLERANCE -> {
                // TV adiantada: uma pausinha do tamanho da diferença
                web.evaluateJavascript("pause()", null)
                ytHoldUntil = now + diff.coerceAtMost(4000)
                ui.postDelayed({ if (kind == "youtube" && state?.playing == true) web.evaluateJavascript("play()", null) }, diff.coerceAtMost(4000))
                ytCorrectAfter = now + diff + 20_000; ytDiffs.clear()
            }
        }
    }

    private fun setYtRate(r: Double) {
        if (r == ytRate) return
        ytRate = r
        web.evaluateJavascript("rate($r)", null)
    }

    inner class YtBridge(private val owner: YtWebView) {
        @JavascriptInterface
        fun onState(st: Int, posMs: Double, durMs: Double) {
            val t = SystemClock.elapsedRealtime()
            ui.post {
                if (owner !== web) return@post
                ytState = st
                ytPos = posMs.toLong()
                ytPosAt = t
                if (durMs > 0) ytDur = durMs.toLong()
            }
        }

        @JavascriptInterface
        fun onPrimed() { ui.post { if (owner === web) ytPrimed = true } }

        @JavascriptInterface
        fun onRates(json: String) {
            ui.post {
                if (owner !== web) return@post
                try {
                    val a = org.json.JSONArray(json)
                    ytRates = (0 until a.length()).map { a.getDouble(it) }
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun onError(code: String) {
            ui.post {
                if (owner !== web) return@post
                val msg = when (code) {
                    "101", "150", "152", "153" -> "o dono do vídeo não deixa tocar fora do YouTube"
                    "100" -> "vídeo não encontrado"
                    else -> "erro do YouTube $code"
                }
                report(JSONObject().put("t", "error").put("msg", msg))
                kind = "youtube"
                statusText.text = "Esse vídeo não pode tocar aqui: $msg"
                overlay.visibility = View.VISIBLE
            }
        }
    }
}
