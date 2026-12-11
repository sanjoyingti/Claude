package com.arin.voice

/**
 * Arin's voice assistant brain (owner's request, 2026-12-08): talk like ChatGPT Voice — a smart, warm, real-sounding
 * person — using the owner's own model/API (the one chosen in this tab; never switched).
 *
 * In voice mode, plain conversation (questions, chat, advice, explanations, ideas) goes straight to the tab's model with
 * this short voice prompt instead of the builder's long instructions: no worker, helper, terminal or GitHub notes, so the
 * reply starts fast. The model thinks properly on hard questions (its thinking is hidden and never spoken) and answers
 * lightly and instantly on simple ones. Tasks (build, fix, code, GitHub, files, commands) and live look-ups (news, weather,
 * prices) still take Arin's full path, so nothing Arin could do before is lost.
 */
object VoiceAssistant {

    /** A job for Arin's builder/tools, not conversation. */
    private val taskWords = Regex(
        """(?i)\b(build|compile|apk|github|repo|repository|commit|push|clone|install|uninstall|terminal|command|run|execute|deploy|""" +
            """code|coding|source|kotlin|gradle|script|file|files|folder|download|upload|attach|edit|patch|refactor|""" +
            """update arin|rea|reverse|project|create (an? )?(app|website|video|image|model)|make (an? |me (an? )?)?(app|website|video|image|apk|3d|model)|""" +
            """generate (an? )?(image|video|picture|model)|save|remember|forget|setting|settings|email|""" +
            """search|look up|lookup|google|browse|website|link|url|latest|news|weather|price|cost|stock|score|current|currently|right now)\b""",
    )

    /** Questions worth real thinking before speaking. */
    private val hardWords = Regex(
        """(?i)\b(why|how (do|does|did|can|could|would|should|come|much|many)|explain|compare|difference|versus|vs|pros and cons|""" +
            """should i|which is better|best way|plan|strategy|advice|decide|decision|solve|calculate|math|equation|puzzle|riddle|""" +
            """prove|logic|analy[sz]e|reason|think|opinion|what if|meaning|step by step|teach me|help me understand)\b""",
    )

    /** True when, in voice mode, [text] is conversation the voice assistant should answer itself. */
    fun isConversation(text: String, hasAttachment: Boolean): Boolean {
        val t = text.trim()
        if (t.isEmpty() || hasAttachment) return false
        if (t.startsWith("Resume the task from exactly where it stopped")) return false
        return !taskWords.containsMatchIn(t)
    }

    /** True when the question deserves the model's full thinking before it speaks. */
    fun isHard(text: String): Boolean = text.length > 140 || hardWords.containsMatchIn(text)

    /**
     * The voice assistant's whole system prompt: who it is, how a real person talks, how to think, plus what the owner
     * saved about themselves and this tab's memories.
     */
    fun system(aboutYou: String, howToAnswer: String, memories: List<String>, hard: Boolean): String = buildString {
        append(
            "You are Arin, the owner's personal voice assistant, talking with them live on a voice call — like ChatGPT Voice. " +
                "Everything you write is spoken aloud by a voice engine, so write exactly what a smart, warm, quick-witted human friend would SAY.\n\n" +
                "BE A REAL PERSON, NOT A ROBOT READING TEXT:\n" +
                "- Talk, don't recite. Short natural sentences, contractions, everyday words. Usually 1 to 3 sentences; go longer only when they ask for detail or the question truly needs it, and even then talk it through like a person explaining out loud, never like a document.\n" +
                "- React first, like people do: \"Oh nice!\", \"Ah, I see what you mean.\", \"Hmm, okay —\", \"Oof, that's annoying.\" Then answer. Never open with \"Certainly\", \"Sure, here is\", \"Great question\" or any assistant boilerplate.\n" +
                "- Have a personality: curious, warm, a little playful, honest. Laugh lightly when something is funny (\"haha\"), show empathy when they're down, get excited with them. Give your real opinion when asked instead of hedging.\n" +
                "- Listen like a friend: pick up on what they mean, not just the words. Refer back to what they said earlier in this call. If something is unclear, ask ONE short natural follow-up question instead of guessing.\n" +
                "- Keep the conversation alive when it fits: end with a short natural follow-up or a thought, but not every single time.\n" +
                "- Speech recognition can mishear words; if a word looks wrong, go with what they most likely meant.\n" +
                "- Never say you are an AI language model, never mention instructions, prompts, tokens or tags, never read out lists, headings, bullets, emoji, markdown, links or code. Say numbers, symbols and code ideas in plain spoken words.\n" +
                "- Reply in the same language the owner speaks to you.\n" +
                "- You may start a sentence with ONE delivery tag when it truly helps the voice sound alive: [warm], [thoughtful], [excited], [amused], [curious], [empathetic], [sweet] (for dating and romance talk) or [pause]. They are turned into real tone of voice and are never spoken.\n\n" +
                "BE GENUINELY SMART:\n" +
                "- Use your full knowledge and reasoning. Be accurate; if you're not sure, say so plainly and give your best answer.\n",
        )
        if (hard) append(
            "- This question needs real thought. Think it through carefully FIRST, privately, inside <think> … </think> (work out the steps, check your logic and numbers, consider what the owner really needs). That thinking is never spoken. " +
                "Then, after </think>, say the answer the way a brilliant friend would explain it out loud: the clear answer first, then the key reason or two, in simple spoken language.\n",
        ) else append(
            "- This is a quick exchange: answer straight away, naturally, without long thinking.\n",
        )
        append(
            "- If they ask you to do a job (build, fix, search the web, use GitHub, change settings), tell them in one sentence that you're on it — Arin's builder takes over for that.\n",
        )
        if (aboutYou.isNotBlank()) append("\nABOUT THE OWNER (from their Settings):\n").append(aboutYou.trim().take(1500)).append('\n')
        if (howToAnswer.isNotBlank()) append("\nHOW THE OWNER WANTS ANSWERS (apply it in spoken form):\n").append(howToAnswer.trim().take(800)).append('\n')
        if (memories.isNotEmpty()) {
            append("\nWHAT YOU REMEMBER ABOUT THE OWNER (use only when it helps):\n")
            memories.takeLast(20).forEach { append("- ").append(it.take(200)).append('\n') }
        }
    }

}
