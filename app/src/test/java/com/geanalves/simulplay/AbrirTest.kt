package com.geanalves.simulplay

import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** Abre o app da TV e passa pelas telas principais: se alguma coisa quebrar ao abrir, este teste falha. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
class AbrirTest {
    private fun idle(ms: Long = 300) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms)) }

    @Test fun abreEPassaPelasTelas() {
        val ctrl = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = ctrl.get()
        idle(1500)
        a.onSearching(); idle()
        a.onConnected("Galaxy do Gean", "127.0.0.1"); idle()
        // festa ligada, nada tocando (tela inicial)
        val party = JSONObject().put("t", "party").put("on", true).put("style", "balada").put("url", "http://192.168.1.10:47802/festa")
            .put("idle", true).put("items", JSONArray()).put("wifi", "WIFI:T:WPA;S:Casa;P:12345678;;").put("wifiName", "Casa")
        a.onMessage(party); idle(1500)
        // começa uma música do YouTube
        a.onMessage(JSONObject().put("t", "load").put("id", 1).put("kind", "youtube").put("url", "aaaaaaaaaaa").put("title", "Ana Castela - Boiadeira"))
        a.onMessage(JSONObject().put("t", "state").put("id", 1).put("playing", true).put("pos", 0).put("at", 0))
        val now = JSONObject().put("title", "Ana Castela - Boiadeira").put("by", "Gean").put("likes", 2).put("pos", 1000).put("dur", 200000).put("playing", true)
        val items = JSONArray().put(JSONObject().put("title", "Evidências").put("by", "Ana").put("in", 199000).put("thumb", "").put("likes", 0))
        a.onMessage(JSONObject(party.toString()).put("idle", false).put("now", now).put("items", items)
            .put("new", JSONObject().put("seq", 1).put("title", "Evidências").put("by", "Ana").put("idx", 0).put("in", 199000)))
        idle(3000)
        a.onMessage(JSONObject(party.toString()).put("idle", false).put("now", now).put("items", items)
            .put("new", JSONObject().put("seq", 2).put("title", "Leão").put("by", "Léo").put("idx", 0).put("in", 199000)))
        idle(65_000) // passa um minuto: barra aparece e some
        a.onMessage(JSONObject().put("t", "stop")); idle()
        a.onDisconnected(); idle()
        ctrl.pause().stop().destroy()
    }
}
