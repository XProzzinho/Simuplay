package com.geanalves.simulplay

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * DJ da Festa: a pessoa fala ou escreve o pedido ("toca Evidências do Chitãozinho"),
 * a IA entende o que é a música, procura no YouTube e põe pra tocar nas TVs.
 * Funciona sem chave de API.
 */
object MusicAi {
    data class Found(val id: String, val title: String, val channel: String, val durMs: Long)

    private val FILLER = listOf(
        "dj da festa", "dj ia", "dj", "ia", "ei", "oi", "olá", "ola", "por favor", "por gentileza", "pra mim", "para mim", "pra nós", "pra gente",
        "toca", "toque", "tocar", "coloca", "coloque", "colocar", "põe", "poe", "põem", "bota", "bote", "botar",
        "manda", "mande", "solta", "solte", "quero ouvir", "quero escutar", "eu quero", "quero", "queria", "procura", "procure",
        "pesquisa", "pesquise", "a música", "a musica", "uma música", "uma musica", "música", "musica", "o som", "som", "aí", "ai", "agora",
    )

    /** tira as palavras de pedido e deixa só o nome da música/cantor */
    fun clean(raw: String): String {
        var s = " " + raw.lowercase().replace(Regex("[!?.,;:]"), " ").replace(Regex("\\s+"), " ").trim() + " "
        var changed = true
        while (changed) {
            changed = false
            for (f in FILLER.sortedByDescending { it.length }) {
                val p = " $f "
                if (s.startsWith(p)) { s = " " + s.removePrefix(p); changed = true }
                if (s.endsWith(p)) { s = s.removeSuffix(p) + " "; changed = true }
            }
        }
        // "evidências do chitãozinho" -> "evidências chitãozinho" fica melhor na busca
        s = s.replace(Regex(" (do|da|de|dos|das) (?=\\S)"), " ").replace(Regex("\\s+"), " ").trim()
        return s.ifBlank { raw.trim() }
    }

    /** procura no YouTube e devolve as melhores opções (sem ao vivo, sem vídeo enorme) */
    fun search(query: String, max: Int = 5): List<Found> {
        val c = URL("https://www.youtube.com/results?hl=pt-BR&gl=BR&search_query=" + URLEncoder.encode(query, "UTF-8"))
            .openConnection() as HttpURLConnection
        c.connectTimeout = 7000; c.readTimeout = 9000
        // tem que ser navegador de computador: com cara de celular o YouTube manda a versão m.youtube, noutro formato
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36")
        c.setRequestProperty("Accept-Language", "pt-BR,pt;q=0.9")
        c.setRequestProperty("Cookie", "CONSENT=YES+1; SOCS=CAI")
        val code = c.responseCode
        if (code !in 200..299) { lastError = "o YouTube respondeu $code"; return emptyList() }
        val html = c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        val r = parse(html)
        lastError = when {
            r.isNotEmpty() -> null
            html.contains("consent.") || html.contains("/sorry/") -> "o YouTube pediu confirmação (${html.length / 1024} KB)"
            !html.contains("ytInitialData") -> "página do YouTube diferente (${html.length / 1024} KB)"
            else -> "nenhum vídeo na página (${html.length / 1024} KB)"
        }
        return r.take(max)
    }

    fun parse(html: String): List<Found> {
        val at = html.indexOf("ytInitialData")
        if (at < 0) return emptyList()
        val json: String = run {
            val q = html.indexOf("= '", at)
            val b = html.indexOf('{', at)
            if (q in at..(at + 20) && (b < 0 || q < b)) {
                // versão de celular (m.youtube): o JSON vem como texto com \x7b etc.
                val end = html.indexOf("';", q + 3)
                if (end < 0) return emptyList()
                unescapeJs(html.substring(q + 3, end))
            } else {
                val end = html.indexOf(";</script>", b)
                if (b < 0 || end < 0) return emptyList()
                html.substring(b, end)
            }
        }
        val root = try { JSONObject(json) } catch (_: Exception) { return parseLoose(html) }
        val out = mutableListOf<Found>()
        walk(root, out)
        return out.distinctBy { it.id }
    }

    private fun unescapeJs(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < s.length) {
                val n = s[i + 1]
                if (n == 'x' && i + 3 < s.length) { sb.append(s.substring(i + 2, i + 4).toInt(16).toChar()); i += 4; continue }
                if (n == 'u' && i + 5 < s.length) { sb.append(s.substring(i + 2, i + 6).toInt(16).toChar()); i += 6; continue }
                sb.append(when (n) { 'n' -> '\n'; 't' -> '\t'; else -> n }); i += 2; continue
            }
            sb.append(ch); i++
        }
        return sb.toString()
    }

    /** último motivo de não ter achado nada (aparece na página da festa) */
    @Volatile var lastError: String? = null

    /** jeito reserva: acha os vídeos direto no texto, sem montar o JSON inteiro (TV fraca / formato diferente) */
    fun parseLoose(html: String): List<Found> {
        val out = mutableListOf<Found>()
        val re = Regex(""""videoRenderer":\{"videoId":"([A-Za-z0-9_-]{11})"""")
        for (m in re.findAll(html)) {
            val chunk = html.substring(m.range.first, minOf(html.length, m.range.first + 8000))
            val title = Regex(""""title":\{"runs":\[\{"text":"((?:[^"\\]|\\.)*)"""").find(chunk)?.groupValues?.get(1)
                ?.replace("\\u0026", "&")?.replace("\\\"", "\"") ?: continue
            val len = Regex(""""lengthText":\{.{0,250}?"simpleText":"([0-9:]+)"""").find(chunk)?.groupValues?.get(1) ?: continue
            val ms = len.split(':').fold(0L) { acc, p -> acc * 60 + (p.toLongOrNull() ?: 0) } * 1000
            if (ms <= 0 || ms > 15 * 60_000) continue
            val ch = Regex(""""ownerText":\{"runs":\[\{"text":"((?:[^"\\]|\\.)*)"""").find(chunk)?.groupValues?.get(1) ?: ""
            out += Found(m.groupValues[1], title, ch, ms)
        }
        return out.distinctBy { it.id }
    }

    /** guarda resultados vindos de fora (busca feita pelo celular) pra poder escolher pelo id */
    fun remember(list: List<Found>) = synchronized(seen) { list.forEach { seen[it.id] = it }; while (seen.size > 80) seen.remove(seen.keys.first()) }

    private fun walk(node: Any?, out: MutableList<Found>) {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("videoRenderer")?.let { v -> toFound(v)?.let { out += it } }
                val keys = node.keys()
                while (keys.hasNext()) { val k = keys.next(); if (k != "videoRenderer") walk(node.opt(k), out) }
            }
            is JSONArray -> for (i in 0 until node.length()) walk(node.opt(i), out)
        }
    }

    private fun toFound(v: JSONObject): Found? {
        val id = v.optString("videoId").takeIf { it.length == 11 } ?: return null
        val title = v.optJSONObject("title")?.optJSONArray("runs")?.optJSONObject(0)?.optString("text")
            ?: v.optJSONObject("title")?.optString("simpleText") ?: return null
        val len = v.optJSONObject("lengthText")?.optString("simpleText") ?: return null // sem duração = ao vivo
        val ms = len.split(':').fold(0L) { acc, p -> acc * 60 + (p.toLongOrNull() ?: 0) } * 1000
        if (ms <= 0 || ms > 15 * 60_000) return null // pula vídeo de horas (coletâneas)
        val ch = v.optJSONObject("ownerText")?.optJSONArray("runs")?.optJSONObject(0)?.optString("text") ?: ""
        return Found(id, title, ch, ms)
    }

    /** entende o pedido e acha a melhor música (null se não achou) */
    fun find(raw: String): Found? = findAll(raw).firstOrNull()

    /** entende o pedido e devolve a lista de opções (com capa), pra pessoa escolher */
    fun findAll(raw: String, max: Int = 6): List<Found> {
        val q = clean(raw)
        if (q.isBlank()) return emptyList()
        val r = try { search(q, max).ifEmpty { search("$q música", max) } }
            catch (e: Exception) { lastError = "a TV não conseguiu falar com o YouTube (${e.javaClass.simpleName})"; emptyList() }
        synchronized(seen) { r.forEach { seen[it.id] = it }; while (seen.size > 80) seen.remove(seen.keys.first()) }
        return r
    }

    /** músicas que já apareceram numa busca (a página do QR Code escolhe pelo id) */
    private val seen = LinkedHashMap<String, Found>()
    fun byId(id: String): Found? = synchronized(seen) { seen[id] }

    fun cover(id: String) = "https://i.ytimg.com/vi/$id/hqdefault.jpg"
    fun minutes(ms: Long): String { val s = ms / 1000; return "%d:%02d".format(s / 60, s % 60) }

}
