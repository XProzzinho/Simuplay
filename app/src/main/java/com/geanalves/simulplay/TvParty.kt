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
 * Festa só com a TV (sem o celular conectado): a própria TV mostra o QR code,
 * recebe os pedidos (página da festa), procura no YouTube, guarda a fila e toca.
 * Quando um celular com o Transmiplay conecta, ele assume e isto desliga.
 */
class TvParty(
    private val ctx: Context,
    private val tvName: String,
    /** manda um comando de tocar pro player da TV (mesmo formato que o celular manda) */
    private val play: (JSONObject) -> Unit,
    /** atualiza o painel da festa na TV */
    private val panel: (JSONObject) -> Unit,
) {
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

    private val limit = 3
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
    private fun startSong(s: Song) {
        current = s; ended = false; durMs = s.dur
        playId++
        val id = playId
        synchronized(played) { played[s.id] = System.currentTimeMillis() }
        playing = false; basePos = 0; baseAt = SystemClock.elapsedRealtime()
        ui.post { play(JSONObject().put("t", "load").put("id", id).put("kind", "youtube").put("url", s.id).put("title", s.title).put("local", false)) }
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

    private fun next() {
        val n = if (queue.isNotEmpty()) queue.removeAt(0) else null
        if (n != null) startSong(n) else {
            ended = true; playing = false; basePos = position()
            sendState()
        }
    }

    /** o player da TV avisa: duração, acabou, erro */
    fun onReport(j: JSONObject) = synchronized(lock) {
        if (j.optInt("id", playId) != playId) return
        when (j.optString("t")) {
            "info" -> j.optLong("dur").takeIf { it > 0 }?.let { durMs = it }
            "ended" -> next()
            "error" -> next() // vídeo que não toca fora do YouTube: pula
        }
    }

    /** controle remoto da TV */
    fun onKey(k: String) = synchronized(lock) {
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
                    // DJ automático: a fila vai acabar
                    if (cur != null && playing && queue.isEmpty() && durMs > 30_000 && durMs - position() in 1..45_000) autoNext(cur)
                    // segurança: passou do fim e o player não avisou
                    if (cur != null && playing && durMs > 0 && position() > durMs + 4000) next()
                }
                panel(panelJson())
            } catch (_: Exception) {}
            ui.postDelayed(this, 2000)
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
                val found = MusicAi.search("$artist música", 10).filter { it.id !in skip && it.id != cur.id }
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
        if (mine >= limit) return "Você já tem $mine músicas na fila. Espera uma tocar pra pedir outra!"
        if (by != null) people[by] = (people[by] ?: 0) + 1
        val firstAuto = queue.indexOfFirst { it.auto }
        if (firstAuto >= 0) queue.add(firstAuto, s) else queue += s
        newSeq++; lastNew = s
        if (current == null || ended) next()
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
            .put("now", current?.takeIf { !ended }?.let { JSONObject().put("title", it.title).put("by", it.by ?: "") })
            .put("items", items).put("count", queue.size).put("left", t)
            .put("idle", current == null || ended)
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

    private fun idOf(by: String?, ip: String) = by?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "ip:$ip"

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
                    JSONObject().put("on", true).put("solo", true).put("group", "da TV").put("host", tvName).put("limit", limit)
                        .put("now", current?.takeIf { !ended }?.let { JSONObject().put("title", it.title).put("by", it.by ?: "").put("playing", playing).put("thumb", it.thumb) })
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
                add(Song(yt, title.take(80), by, idOf(by, ip), 0), by)?.let { err(out, it); return }
                json(out, JSONObject().put("ok", true).put("title", title))
            }
            "/festa/ia" -> {
                val b = body(inp, len)
                val by = param(b, "n")?.trim()?.take(30)?.ifBlank { null }
                val id = param(b, "id")?.trim() ?: ""
                if (id.isNotEmpty()) {
                    val f = MusicAi.byId(id) ?: run { err(out, "Essa sumiu da lista. Pesquisa de novo.", "404 Not Found"); return }
                    add(Song(f.id, f.title.take(80), by, idOf(by, ip), f.durMs), by)?.let { err(out, it); return }
                    json(out, JSONObject().put("ok", true).put("title", f.title).put("canal", f.channel)); return
                }
                val pedido = param(b, "q")?.trim()?.take(120) ?: ""
                if (pedido.isBlank()) { err(out, "Fala qual música você quer", "400 Bad Request"); return }
                val list = try { MusicAi.findAll(pedido) } catch (_: Exception) { emptyList() }
                if (list.isEmpty()) { err(out, "Não achei essa música. Tenta com o nome do cantor junto.", "404 Not Found"); return }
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
            "/festa/dono" -> { body(inp, len); err(out, "Sem o celular conectado, use o controle da TV pra pular ou pausar.", "403 Forbidden") }
            "/festa/enviar" -> err(out, "Mandar arquivo só funciona com o celular do Transmiplay conectado. Procura a música no botão DJ!", "400 Bad Request")
            else -> err(out, "não achei", "404 Not Found")
        }
    }
}
