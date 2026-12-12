package com.geanalves.simulplay

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import kotlin.concurrent.thread

/**
 * A TV é a central da festa: ela mesma mostra o QR code, recebe os pedidos (página da festa),
 * procura no YouTube, guarda a fila e toca, com ou sem o celular por perto.
 * O celular vira um controle: mostra o QR/senha, muda os ajustes e manda pedidos.
 * Se o celular mandar algo direto (vídeo, música dele), a TV toca isso e depois volta pra fila.
 */
class TvParty(
    private val ctx: Context,
    private val tvName: String,
    /** manda um comando de tocar pro player da TV (mesmo formato que o celular manda) */
    private val play: (JSONObject) -> Unit,
    /** atualiza o painel da festa na TV */
    private val panel: (JSONObject) -> Unit,
    /** travar/destravar a TV (modo dono) */
    private val lockTv: (Boolean) -> Unit = {},
    /** avisa o celular que algo mudou (senha, ajustes) */
    private val changed: () -> Unit = {},
    /** manda um pedido pro celular (false = nenhum celular conectado) */
    private val askPhone: (JSONObject) -> Boolean = { false },
) {
    // ---------------------------------------------------------------- busca pelo celular (reserva)

    private val pendingSearch = java.util.concurrent.ConcurrentHashMap<Int, java.util.concurrent.ArrayBlockingQueue<List<MusicAi.Found>>>()
    private var searchSeq = 0

    /** a TV não achou: pede pro celular procurar (espera até 12 s) */
    private fun searchByPhone(q: String): List<MusicAi.Found> {
        val rid = synchronized(pendingSearch) { ++searchSeq }
        val box = java.util.concurrent.ArrayBlockingQueue<List<MusicAi.Found>>(1)
        pendingSearch[rid] = box
        return try {
            if (!askPhone(JSONObject().put("t", "search").put("q", q).put("rid", rid))) emptyList()
            else box.poll(12, java.util.concurrent.TimeUnit.SECONDS) ?: emptyList()
        } finally { pendingSearch.remove(rid) }
    }

    /** resposta do celular */
    fun onSearchResult(j: JSONObject) {
        val a = j.optJSONArray("list") ?: JSONArray()
        val list = (0 until a.length()).mapNotNull { i ->
            a.optJSONObject(i)?.let { MusicAi.Found(it.optString("id"), it.optString("title"), it.optString("canal"), it.optLong("dur")) }
        }.filter { it.id.length == 11 }
        MusicAi.remember(list)
        pendingSearch[j.optInt("rid")]?.offer(list)
    }

    private val prefs = ctx.getSharedPreferences("tvparty", Context.MODE_PRIVATE)
    /** a TV está comandando o que toca (false = o celular mandou algo direto) */
    @Volatile var driving = true; private set
    val pin: String get() = prefs.getString("pin", null) ?: (1000 + java.util.Random().nextInt(9000)).toString().also { prefs.edit().putString("pin", it).apply() }
    private var limit: Int
        get() = prefs.getInt("limit", 3)
        set(v) { prefs.edit().putInt("limit", v.coerceIn(1, 20)).apply() }
    private var autoDj: Boolean
        get() = prefs.getBoolean("auto", true)
        set(v) { prefs.edit().putBoolean("auto", v).apply() }
    private val fadeMs = 5000L
    private var fadeFor = -1
    private var tickN = 0
    private var releaseToken = 0
    private class Song(val id: String, val title: String, val by: String?, val who: String, val dur: Long, val auto: Boolean = false) {
        val qid = seq++
        val voters = HashSet<String>()
        val thumb get() = "https://i.ytimg.com/vi/$id/mqdefault.jpg"
        companion object { var seq = 1 }
    }

    private val ui = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val queue = ArrayList<Song>()
    private var current: Song? = null
    private var playing = false
    private var basePos = 0L
    private var baseAt = 0L
    private var playId = 100_000
    private var durMs = 0L
    private var ended = false
    private val played = LinkedHashMap<String, Long>()
    private val people = LinkedHashMap<String, Int>()
    private val bestLiked = LinkedHashMap<String, Int>()
    private var newSeq = 0
    private var lastNew: Song? = null
    private var autoBusy = false
    private var autoFor = -1
    @Volatile private var running = false
    private var server: ServerSocket? = null

    private val repeatMs = 45 * 60_000L

    // ---------------------------------------------------------------- ligar / desligar

    fun start() {
        if (running) return
        running = true
        thread(name = "tv-festa", isDaemon = true) {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(java.net.InetSocketAddress(Proto.HTTP_PORT))
                server = ss
                while (running) {
                    val s = try { ss.accept() } catch (_: Exception) { break }
                    thread(isDaemon = true) { handle(s) }
                }
            } catch (_: Exception) {}
        }
        ui.post(tick)
    }

    fun stop() {
        running = false
        ui.removeCallbacks(tick)
        try { server?.close() } catch (_: Exception) {}
        server = null
    }

    fun url(): String? = localIp()?.let { "http://$it:${Proto.HTTP_PORT}/festa" }

    private fun localIp(): String? = try {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .sortedBy { if (it.name.startsWith("wlan")) 0 else if (it.name.startsWith("eth")) 1 else 2 }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is java.net.Inet4Address && it.isSiteLocalAddress }?.hostAddress
    } catch (_: Exception) { null }

    // ---------------------------------------------------------------- tocar

    private fun position(): Long = if (playing) basePos + (SystemClock.elapsedRealtime() - baseAt).coerceAtLeast(0) else basePos

    /** começa uma música (chamado com o lock) */
    private fun startSong(s: Song, fade: Boolean = false) {
        current = s; ended = false; durMs = s.dur
        playId++
        val id = playId
        synchronized(played) { played[s.id] = System.currentTimeMillis() }
        playing = false; basePos = 0; baseAt = SystemClock.elapsedRealtime()
        val load = JSONObject().put("t", "load").put("id", id).put("kind", "youtube").put("url", s.id).put("title", s.title).put("local", false)
        if (fade) load.put("fade", fadeMs) // passagem sem pausa: a antiga abaixa enquanto a nova sobe
        ui.post { play(load) }
        // dá um tempinho pro vídeo carregar e começa
        ui.postDelayed({
            synchronized(lock) {
                if (playId != id) return@postDelayed
                playing = true; basePos = 0; baseAt = SystemClock.elapsedRealtime() + 1500
                sendState()
            }
        }, 3000)
    }

    private fun sendState() {
        val j = JSONObject().put("t", "state").put("id", playId).put("playing", playing).put("pos", basePos).put("at", baseAt)
        ui.post { play(j) }
    }

    private fun next(fade: Boolean = false) {
        val n = if (queue.isNotEmpty()) queue.removeAt(0) else null
        if (n != null) startSong(n, fade) else {
            ended = true; playing = false; basePos = position()
            sendState()
        }
    }

    /** o player da TV avisa: duração, acabou, erro */
    fun onReport(j: JSONObject) = synchronized(lock) {
        if (!driving || j.optInt("id", playId) != playId) return
        when (j.optString("t")) {
            "info" -> j.optLong("dur").takeIf { it > 0 }?.let { durMs = it }
            "ended" -> next()
            "error" -> next() // vídeo que não toca fora do YouTube: pula
        }
    }

    // ---------------------------------------------------------------- o celular mandou algo direto

    /** o celular mandou tocar algo: a TV deixa ele comandar (a fila espera) */
    fun phoneTookOver() = synchronized(lock) {
        releaseToken++
        if (!driving) return
        driving = false
        playId++ // ignora avisos do que a festa estava tocando
        current = null; playing = false; ended = true
    }

    /** o que o celular mandou acabou: se ele não mandar mais nada, a festa volta */
    fun phoneEnded() {
        val t = ++releaseToken
        ui.postDelayed({ if (releaseToken == t) phoneReleased() }, 5000)
    }

    /** o celular parou (ou desconectou): a festa volta a comandar */
    fun phoneReleased() = synchronized(lock) {
        releaseToken++
        if (driving) return
        driving = true
        current = null; ended = true
        if (queue.isNotEmpty()) next()
        ui.post { try { panel(panelJson()) } catch (_: Exception) {} }
        Unit
    }

    // ---------------------------------------------------------------- ajustes (vêm do celular)

    /** o que o celular precisa saber pra mostrar a festa da TV */
    fun info(): JSONObject = JSONObject().put("t", "tvparty").put("url", url() ?: "").put("pin", pin)
        .put("limit", limit).put("auto", autoDj).put("wifi_ssid", prefs.getString("wifi_ssid", "") ?: "")

    /** Wi-Fi da festa (nome e senha vêm do celular): vira um QR que conecta direto */
    private fun wifiQr(): String {
        val ssid = prefs.getString("wifi_ssid", "") ?: ""
        if (ssid.isBlank()) return ""
        val pass = prefs.getString("wifi_pass", "") ?: ""
        fun esc(v: String) = v.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace(":", "\\:").replace("\"", "\\\"")
        return if (pass.isEmpty()) "WIFI:T:nopass;S:${esc(ssid)};;" else "WIFI:T:WPA;S:${esc(ssid)};P:${esc(pass)};;"
    }

    fun applyCfg(j: JSONObject) {
        if (j.has("wifi_ssid")) prefs.edit().putString("wifi_ssid", j.optString("wifi_ssid").take(64))
            .putString("wifi_pass", j.optString("wifi_pass").take(64)).apply()
        if (j.has("limit")) limit = j.optInt("limit", 3)
        if (j.has("auto")) autoDj = j.optBoolean("auto", true)
        if (j.optBoolean("newPin")) prefs.edit().putString("pin", (1000 + java.util.Random().nextInt(9000)).toString()).apply()
        changed()
    }

    /** controle remoto da TV */
    fun onKey(k: String) = synchronized(lock) {
        if (!driving) return
        when (k) {
            "next" -> if (current != null) next()
            "toggle" -> if (current != null && !ended) {
                if (playing) { basePos = position(); playing = false; baseAt = SystemClock.elapsedRealtime() }
                else { playing = true; baseAt = SystemClock.elapsedRealtime() + 300 }
                sendState()
            }
            "fwd", "back" -> if (current != null && playing) {
                basePos = (position() + if (k == "fwd") 10_000 else -10_000).coerceAtLeast(0)
                baseAt = SystemClock.elapsedRealtime() + 300
                sendState()
            }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                synchronized(lock) {
                    val cur = current
                    if (driving && cur != null && playing && !ended) {
                        val rem = durMs - position()
                        // DJ automático: a fila vai acabar
                        if (autoDj && queue.isEmpty() && durMs > 30_000 && rem in 1..45_000) autoNext(cur)
                        // passagem sem pausa: quando falta pouco, a próxima já começa por cima
                        if (queue.isNotEmpty() && durMs > 30_000 && position() > 20_000 && fadeFor != cur.qid && rem in 1..(fadeMs + 4500)) {
                            fadeFor = cur.qid
                            next(fade = true)
                        } else if (durMs > 0 && position() > durMs + 4000) next() // passou do fim e o player não avisou
                    }
                }
                if (tickN++ % 4 == 0) panel(panelJson())
            } catch (_: Exception) {}
            ui.postDelayed(this, 500)
        }
    }

    private fun autoNext(cur: Song) {
        if (autoBusy || autoFor == cur.qid) return
        autoBusy = true; autoFor = cur.qid
        thread(isDaemon = true) {
            try {
                val skip = synchronized(played) { played.filterValues { System.currentTimeMillis() - it < repeatMs }.keys.toHashSet() }
                val artist = cur.title.replace(Regex("""\s*[\(\[][^\)\]]*[\)\]]"""), "").substringBefore(" - ").substringBefore(" | ")
                    .trim().split(' ').take(4).joinToString(" ")
                val found = (try { MusicAi.search("$artist música", 10) } catch (_: Exception) { emptyList() })
                    .ifEmpty { searchByPhone("$artist música") }.filter { it.id !in skip && it.id != cur.id }
                found.take(5).randomOrNull()?.let { f ->
                    synchronized(lock) {
                        if (queue.isEmpty()) queue += Song(f.id, f.title.take(80), "DJ da Festa", "auto", f.durMs, auto = true)
                    }
                }
            } catch (_: Exception) {
            } finally { autoBusy = false }
        }
    }

    // ---------------------------------------------------------------- pedidos

    private fun add(s: Song, by: String?): String? = synchronized(lock) {
        if (current?.id == s.id && !ended) return "Essa está tocando agora! 🎶"
        if (queue.any { it.id == s.id }) return "Essa já está na fila 😉"
        val last = synchronized(played) { played[s.id] }
        if (last != null && System.currentTimeMillis() - last < repeatMs) return "Essa tocou agora há pouco. Escolhe outra!"
        val mine = queue.count { it.who == s.who }
        if (s.who != "dono" && mine >= limit) return "Você já tem $mine músicas na fila. Espera uma tocar pra pedir outra!"
        if (by != null) people[by] = (people[by] ?: 0) + 1
        val firstAuto = queue.indexOfFirst { it.auto }
        if (firstAuto >= 0) queue.add(firstAuto, s) else queue += s
        newSeq++; lastNew = s
        if (driving && (current == null || ended)) next()
        ui.post { try { panel(panelJson()) } catch (_: Exception) {} }
        null
    }

    private fun panelJson(): JSONObject = synchronized(lock) {
        var t = current?.let { if (ended) 0L else (durMs.takeIf { d -> d > 0 } ?: 210_000L) - position() }?.coerceAtLeast(0) ?: 0L
        val items = JSONArray()
        var newIdx = -1; var newIn = 0L
        queue.forEachIndexed { i, s ->
            if (s === lastNew) { newIdx = i; newIn = t }
            if (i < 8) items.put(JSONObject().put("title", s.title).put("by", s.by ?: "").put("in", t).put("thumb", s.thumb).put("likes", s.voters.size))
            t += s.dur.takeIf { it > 0 } ?: 210_000L
        }
        val news = lastNew?.let {
            JSONObject().put("seq", newSeq).put("title", it.title).put("by", it.by ?: "").put("idx", newIdx).put("in", newIn).put("now", it === current)
        }
        val ppl = people.entries.sortedByDescending { it.value }.take(3)
        val songs = bestLiked.entries.filter { it.value > 0 }.sortedByDescending { it.value }.take(3)
        JSONObject().put("t", "party").put("on", true).put("url", url() ?: "").put("style", "neon").put("new", news)
            .put("now", current?.takeIf { !ended && driving }?.let {
                JSONObject().put("title", it.title).put("by", it.by ?: "").put("thumb", it.thumb).put("likes", it.voters.size)
                    .put("pos", position()).put("dur", durMs).put("playing", playing)
            })
            .put("items", items).put("count", queue.size).put("left", t)
            .put("idle", driving && (current == null || ended))
            .put("wifi", wifiQr()).put("wifiName", prefs.getString("wifi_ssid", "") ?: "")
            .put("rank", JSONObject()
                .put("people", JSONArray().apply { ppl.forEach { put(JSONObject().put("n", it.key).put("c", it.value)) } })
                .put("songs", JSONArray().apply { songs.forEach { put(JSONObject().put("t", it.key).put("l", it.value)) } }))
    }

    // ---------------------------------------------------------------- página da festa (HTTP)

    private fun handle(s: Socket) {
        s.use { sock ->
            try {
                sock.soTimeout = 20000
                val inp = BufferedInputStream(sock.getInputStream())
                val out = sock.getOutputStream()
                val request = readLine(inp) ?: return
                var len = 0L
                while (true) {
                    val h = readLine(inp) ?: break
                    if (h.isEmpty()) break
                    if (h.startsWith("content-length:", true)) len = h.substringAfter(':').trim().toLongOrNull() ?: 0
                }
                val parts = request.split(" ")
                if (parts.size < 2) return
                val method = parts[0]
                val path = parts[1].substringBefore('?')
                val query = parts[1].substringAfter('?', "")
                val ip = sock.inetAddress?.hostAddress ?: ""
                route(out, method, path, query, inp, len, ip)
            } catch (_: Exception) {}
        }
    }

    private fun readLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = inp.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
            if (sb.length > 8192) return null
        }
    }

    private fun param(q: String, name: String): String? =
        q.split('&').firstOrNull { it.startsWith("$name=") }?.substringAfter('=')?.let { java.net.URLDecoder.decode(it, "UTF-8") }

    private fun body(inp: InputStream, len: Long): String {
        val b = ByteArray(len.coerceIn(0, 8192).toInt())
        var got = 0
        while (got < b.size) { val n = inp.read(b, got, b.size - got); if (n <= 0) break; got += n }
        return String(b, 0, got)
    }

    private fun send(out: OutputStream, status: String, mime: String, b: ByteArray) {
        out.write(("HTTP/1.1 $status\r\nContent-Type: $mime\r\nContent-Length: ${b.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(b); out.flush()
    }

    private fun json(out: OutputStream, j: JSONObject, status: String = "200 OK") =
        send(out, status, "application/json; charset=utf-8", j.toString().toByteArray())

    private fun err(out: OutputStream, msg: String, status: String = "409 Conflict") = json(out, JSONObject().put("erro", msg), status)

    private fun youtubeId(url: String): String? {
        if (!url.contains("youtu")) return null
        for (p in listOf(Regex("""youtu\.be/([A-Za-z0-9_-]{11})"""), Regex("""[?&]v=([A-Za-z0-9_-]{11})"""),
            Regex("""youtube\.com/(?:shorts|live|embed)/([A-Za-z0-9_-]{11})"""))) p.find(url)?.let { return it.groupValues[1] }
        return null
    }

    private fun youtubeTitle(id: String): String? = try {
        val c = URL("https://www.youtube.com/oembed?format=json&url=https://youtu.be/$id").openConnection() as HttpURLConnection
        c.connectTimeout = 4000; c.readTimeout = 4000
        JSONObject(c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }).optString("title").takeIf { it.isNotBlank() }
    } catch (_: Exception) { null }

    private fun idOf(by: String?, ip: String, b: String = "") =
        if (b.isNotEmpty() && param(b, "pin") == pin) "dono" else by?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "ip:$ip"
    var locked: () -> Boolean = { false }

    private fun route(out: OutputStream, method: String, path: String, query: String, inp: InputStream, len: Long, ip: String) {
        if (path == "/festa" || path == "/festa/" || path == "/") {
            send(out, "200 OK", "text/html; charset=utf-8", ctx.assets.open("festa.html").use { it.readBytes() }); return
        }
        when (path) {
            "/festa/estado" -> {
                val me = param(query, "v") ?: ""
                val j = synchronized(lock) {
                    val q = JSONArray()
                    queue.forEach { s ->
                        q.put(JSONObject().put("title", s.title).put("by", s.by ?: "").put("thumb", s.thumb).put("q", s.qid)
                            .put("likes", s.voters.size).put("liked", me in s.voters).put("auto", s.auto))
                    }
                    JSONObject().put("on", true).put("noUpload", true).put("group", "da TV").put("host", tvName).put("limit", limit)
                        .put("locked", locked())
                        .put("now", current?.takeIf { !ended && driving }?.let { JSONObject().put("title", it.title).put("by", it.by ?: "").put("playing", playing).put("thumb", it.thumb) })
                        .put("queue", q)
                }
                json(out, j)
            }
            "/festa/link" -> {
                val b = body(inp, len)
                val url = param(b, "u")?.trim() ?: ""
                val by = param(b, "n")?.trim()?.take(30)?.ifBlank { null }
                val yt = youtubeId(url) ?: run { err(out, "Sem o celular conectado, só dá pra pôr link do YouTube (ou procurar no botão DJ)", "400 Bad Request"); return }
                val title = youtubeTitle(yt) ?: "YouTube"
                add(Song(yt, title.take(80), by, idOf(by, ip, b), 0), by)?.let { err(out, it); return }
                json(out, JSONObject().put("ok", true).put("title", title))
            }
            "/festa/ia" -> {
                val b = body(inp, len)
                val by = param(b, "n")?.trim()?.take(30)?.ifBlank { null }
                val id = param(b, "id")?.trim() ?: ""
                if (id.isNotEmpty()) {
                    val f = MusicAi.byId(id) ?: run { err(out, "Essa sumiu da lista. Pesquisa de novo.", "404 Not Found"); return }
                    add(Song(f.id, f.title.take(80), by, idOf(by, ip, b), f.durMs), by)?.let { err(out, it); return }
                    json(out, JSONObject().put("ok", true).put("title", f.title).put("canal", f.channel)); return
                }
                val pedido = param(b, "q")?.trim()?.take(120) ?: ""
                if (pedido.isBlank()) { err(out, "Fala qual música você quer", "400 Bad Request"); return }
                var list = try { MusicAi.findAll(pedido) } catch (_: Exception) { emptyList() }
                val why = MusicAi.lastError
                if (list.isEmpty()) list = searchByPhone(pedido) // a TV não achou: tenta pelo celular
                if (list.isEmpty()) {
                    err(out, "Não achei essa música. Tenta com o nome do cantor junto." + (why?.let { " (TV: $it)" } ?: ""), "404 Not Found"); return
                }
                val arr = JSONArray()
                list.forEach { f -> arr.put(JSONObject().put("id", f.id).put("title", f.title).put("canal", f.channel).put("dur", MusicAi.minutes(f.durMs)).put("capa", MusicAi.cover(f.id))) }
                json(out, JSONObject().put("ok", true).put("lista", arr))
            }
            "/festa/curtir" -> {
                val b = body(inp, len)
                val qid = param(b, "q")?.toIntOrNull() ?: -1
                val v = param(b, "v")?.take(40)?.ifBlank { null } ?: "ip:$ip"
                val r = synchronized(lock) {
                    val s = queue.firstOrNull { it.qid == qid } ?: return@synchronized null
                    val liked = if (v in s.voters) { s.voters.remove(v); false } else { s.voters.add(v); true }
                    bestLiked[s.title] = maxOf(bestLiked[s.title] ?: 0, s.voters.size)
                    val sorted = queue.sortedWith(compareBy<Song> { if (it.auto) 1 else 0 }.thenByDescending { it.voters.size })
                    queue.clear(); queue.addAll(sorted)
                    JSONObject().put("ok", true).put("liked", liked).put("likes", s.voters.size)
                }
                if (r == null) err(out, "Essa já saiu da fila", "404 Not Found") else json(out, r)
            }
            "/festa/dono" -> {
                val b = body(inp, len)
                if (param(b, "pin") != pin) { Thread.sleep(800); err(out, "Senha errada", "403 Forbidden"); return }
                val qid = param(b, "q")?.toIntOrNull() ?: -1
                when (param(b, "a") ?: "check") {
                    "skip" -> synchronized(lock) { if (driving) next() }
                    "toggle" -> onKey("toggle")
                    "remove" -> synchronized(lock) { queue.removeAll { it.qid == qid } }
                    "top" -> synchronized(lock) { val i = queue.indexOfFirst { it.qid == qid }; if (i > 0) queue.add(0, queue.removeAt(i)) }
                    "clear" -> synchronized(lock) { queue.clear() }
                    "lock" -> ui.post { lockTv(true) }
                    "unlock" -> ui.post { lockTv(false) }
                }
                ui.post { try { panel(panelJson()) } catch (_: Exception) {} }
                json(out, JSONObject().put("ok", true))
            }
            "/festa/enviar" -> err(out, "Mandar arquivo só funciona com o celular do Transmiplay conectado. Procura a música no botão DJ!", "400 Bad Request")
            else -> err(out, "não achei", "404 Not Found")
        }
    }
}
