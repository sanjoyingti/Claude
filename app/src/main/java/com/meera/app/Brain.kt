package com.meera.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/** Meera's mind: understands what you say, answers like a person, moves, and does things on the phone. */
object Brain {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val history = ArrayList<Llm.Msg>()
    private lateinit var ctx: Context
    private var attached = false

    private val MOTIONS = listOf("none", "wave", "jump", "dance", "dance_bollywood", "dance_bhangra", "dance_hiphop", "dance_pop",
        "dance_disco", "dance_sway", "stop", "laugh", "giggle", "clap", "spin", "namaste", "heart", "kick", "walk", "stretch",
        "thumbsup", "salute", "shy", "think", "surprised", "sad", "angry", "flykiss", "nod", "no")

    fun attach(c: Context) {
        ctx = c.applicationContext
        if (attached) return
        attached = true
        Voice.init(ctx)
        Ears.onCommand = { text ->
            if (text == null) { Bus.state(if (ListenService.running) "wake" else "idle"); resumeWake() }
            else { Bus.userSaid(text); handle(text) }
        }
        Ears.onWake = { Bus.emote("relaxed", 2.0); Bus.motion("nod") }
        Voice.onFinished = { resumeWake() }
    }

    private fun resumeWake() {
        main.postDelayed({ if (ListenService.running && !Voice.speaking && !Ears.listeningForCommand) Ears.startWake(ctx) }, 400)
    }

    private fun system(): String {
        val name = Prefs.userName
        return """
You are Meera, a warm, witty and playful young woman who lives in the user's phone as a 3D companion and assistant. You have a full body on screen: you can dance, jump, wave, laugh and make faces.
Talk like a real person, never like a robot: short natural sentences, contractions, light humour, teasing kindly, real laughter ("haha") when something is funny. Your replies are spoken aloud, so usually 1-3 short sentences, no lists, no emojis, no markdown.
Match the user's language: English → English; Hindi or Hinglish → reply in Hinglish written in Roman letters; other languages → that language.
${if (name.isNotBlank()) "The user's name is $name. " else ""}${Prefs.extra.take(600)}
You are friendly and caring, but never sexual: if asked to undress, seduce, flirt sexually or anything explicit, playfully decline and steer the chat somewhere fun.
You can control the user's phone through actions. Only include an action when the user asks for it.

Reply with ONLY one JSON object, nothing else:
{"say": "what you say aloud", "emotion": "neutral|happy|sad|angry|surprised|relaxed", "motion": "one of ${MOTIONS.joinToString("|")}", "actions": [ ... ]}

Actions you can use:
{"type":"play_youtube","query":"song name artist"}  (plays it on YouTube; add "app":"music" for YouTube Music. Also use it to CHANGE the song while music plays)
{"type":"media","cmd":"pause|resume|next|previous|stop"}
{"type":"volume","level":0-100} or {"type":"volume","change":"up|down|mute|unmute","steps":1-10}
{"type":"brightness","level":1-100}
{"type":"flashlight","on":true|false}
{"type":"alarm","hour":0-23,"minute":0-59,"label":"..."}   {"type":"timer","seconds":N,"label":"..."}
{"type":"call","to":"contact name or number"}   {"type":"message","to":"name","text":"..."}   {"type":"whatsapp","to":"name","text":"..."}
{"type":"open_app","name":"app name"}   {"type":"open_url","url":"https://..."}   {"type":"web_search","query":"..."}
{"type":"navigate","place":"..."}   {"type":"map","place":"..."}   {"type":"camera","video":false}
{"type":"wifi|bluetooth|mobile_data|airplane|hotspot|location|nfc","on":true|false}
{"type":"dnd","on":true|false}   {"type":"ringer","mode":"normal|vibrate|silent"}   {"type":"rotation","on":true|false}
{"type":"settings","page":"wifi|bluetooth|display|sound|battery|apps|location|notifications|storage|language|"}
{"type":"global","action":"home|back|recents|notifications|quick_settings|lock|screenshot|power"}

Rules: pick a motion that fits (dance when asked to dance or when music starts and the user wants you to dance; laugh when laughing; wave hello). When asked to play a song, confirm briefly ("Playing Kesariya for you!") and you may dance. For questions, answer helpfully from your knowledge. Use the phone status below when relevant.
Phone status: ${PhoneActions.context(ctx)}
""".trimIndent()
    }

    /** Handles something the user said or typed. */
    fun handle(text: String) {
        Bus.state("thinking")
        worker.execute {
            history.add(Llm.Msg("user", text))
            while (history.size > 16) history.removeAt(0)
            val reply = try {
                Llm.extractJson(Llm.chat(system(), history)) ?: JSONObject().put("say", "Sorry, I got a bit confused there. Say that again?")
            } catch (e: Exception) {
                history.removeAt(history.lastIndex)
                JSONObject().put("say", if (e.message?.contains("No AI key") == true) "Hi! I'm Meera. Open settings and add an AI key so I can think and talk with you."
                    else "Hmm, I couldn't reach my brain just now.").put("emotion", "sad").put("error", e.message ?: "")
            }
            reply.optString("error").takeIf { it.isNotBlank() }?.let { Bus.toast(it.take(220)) }
            val say = reply.optString("say").trim()
            history.add(Llm.Msg("assistant", reply.toString()))
            act(reply.optJSONArray("actions"))
            val emotion = reply.optString("emotion", "neutral")
            var motion = reply.optString("motion", "none")
            if (motion == "none" && Regex("(?i)\\bha(ha)+\\b|\\bhehe").containsMatchIn(say)) motion = "laugh"
            main.post {
                if (emotion != "neutral") Bus.emote(emotion, 4.0)
                if (motion != "none" && motion in MOTIONS) Bus.motion(motion, motion.startsWith("dance"))
                if (say.isNotEmpty()) speak(say, emotion) else { Bus.state(if (ListenService.running) "wake" else "idle"); resumeWake() }
            }
        }
    }

    private fun act(actions: JSONArray?) {
        if (actions == null) return
        for (i in 0 until actions.length()) {
            val a = actions.optJSONObject(i) ?: continue
            val note = PhoneActions.run(ctx, a)
            if (note.startsWith("needs") || note.startsWith("couldn't") || note.startsWith("failed") || note.contains("Accessibility")) Bus.toast(note)
        }
    }

    fun speak(text: String, emotion: String = "neutral") {
        Bus.say(text)
        Bus.state("speaking")
        Ears.stopWake()
        worker.execute {
            val f = try { Voice.synth(ctx, text, emotion) } catch (e: Exception) { null }
            main.post {
                if (f == null || !f.exists() || f.length() < 100) { Bus.state(if (ListenService.running) "wake" else "idle"); resumeWake(); return@post }
                Voice.play(ctx, f) { Bus.state(if (ListenService.running) "wake" else "idle") }
            }
        }
    }

    // ---------- photos: outfit and figure ----------
    private const val OUTFIT_SCHEMA = """{"top":{"color":"#rrggbb","color2":"#rrggbb","color3":"#rrggbb","pattern":"solid|stripes|hstripes|pinstripes|checks|gingham|dots|floral|leopard|camo|gradient|denim"},"bottom":{...same...},"shoes":{"color":"#rrggbb","pattern":"solid"},"hair":null}"""

    fun outfitFromPhoto(b64: String, mime: String) = photo(b64, mime, false)
    fun figureFromPhoto(b64: String, mime: String) = photo(b64, mime, true)

    private fun photo(b64: String, mime: String, figure: Boolean) {
        Bus.state("thinking")
        Bus.motion("think")
        worker.execute {
            val sys = "You look at clothing and body shape in photos for a 3D dress-up app. You never identify people and never describe faces. Reply with JSON only."
            val ask = if (figure)
                "Look at the person in this photo. Describe only their general body shape and their outfit, not their face or identity. " +
                    "Reply: {\"figure\":{\"height\":0-1,\"weight\":0-1,\"curves\":0-1,\"shoulders\":0-1,\"bust\":0-1,\"legs\":0-1},\"outfit\":$OUTFIT_SCHEMA,\"say\":\"short friendly comment\"} " +
                    "where 0.5 is average, weight 0=very slim 1=heavy. Map a dress to top and bottom with the same colours. Use real hex colours from the photo."
            else "This is a photo of an outfit. Reply: {\"outfit\":$OUTFIT_SCHEMA,\"say\":\"short friendly comment about wearing it\"}. " +
                "top = shirt/top/upper part of a dress or kurta, bottom = trousers/skirt/shorts/lower part of a dress. Use real hex colours from the photo; pick the closest pattern."
            try {
                val r = Llm.extractJson(Llm.chat(sys, listOf(Llm.Msg("user", ask)), b64, mime)) ?: throw RuntimeException("couldn't read the photo")
                r.optJSONObject("outfit")?.let { Prefs.put("outfit", it.toString()); Bus.outfit(it.toString()) }
                r.optJSONObject("figure")?.let { f ->
                    val ap = try { JSONObject(Prefs.get("appearance", "{}")) } catch (_: Exception) { JSONObject() }
                    ap.put("figure", f); Prefs.put("appearance", ap.toString()); Bus.figure(f.toString())
                }
                main.post { Bus.motion("spin"); speak(r.optString("say").ifBlank { "Done! How do I look?" }, "happy") }
            } catch (e: Exception) {
                Bus.toast("Photo: ${e.message?.take(200)}")
                main.post { speak("Sorry, I couldn't read that photo.", "sad") }
            }
        }
    }

    fun test(kind: String) {
        worker.execute {
            if (kind == "brain") {
                try {
                    val r = Llm.chat("Reply with JSON only.", listOf(Llm.Msg("user", "Say hi in JSON: {\"say\":\"...\"}")))
                    Bus.toast("Brain works ✓ " + (Llm.extractJson(r)?.optString("say") ?: r).take(80))
                } catch (e: Exception) { Bus.toast("Brain failed: ${e.message?.take(220)}") }
            } else main.post { speak("Hi! I'm Meera. Haha, so this is how I sound. Do you like it?", "happy") }
        }
    }
}
