package com.arin.player.data

enum class EngineMode(val label: String, val desc: String) {
    AUTO("Auto", "Cloud when online, offline model when not"),
    CLOUD("Cloud only", "Best accuracy, needs internet + API key"),
    OFFLINE("Offline only", "Runs on the phone, no internet needed"),
}

enum class CloudProvider(
    val label: String,
    private val base: String,
    val model: String,
    /** Chat models for the translation, tried in this order (OpenAI retires gpt-4.1-mini in January 2027). */
    val chatModels: List<String>,
    val keyHint: String,
) {
    GROQ("Groq (fast, cheap)", "https://api.groq.com/openai/v1", "whisper-large-v3", listOf("openai/gpt-oss-120b", "openai/gpt-oss-20b"), "console.groq.com/keys"),
    OPENAI("OpenAI", "https://api.openai.com/v1", "whisper-1", listOf("gpt-4.1-mini", "gpt-6-luna"), "platform.openai.com/api-keys");

    /** [model] first; the others go on when its free limit is used up. */
    val models get() = if (this == GROQ) listOf(model, "whisper-large-v3-turbo") else listOf(model)

    val transcribeUrl get() = "$base/audio/transcriptions"
    val translateUrl get() = "$base/audio/translations"
    val chatUrl get() = "$base/chat/completions"
}

/** Offline Whisper models. [aheads] is whisper.cpp's preset for exact word times. */
enum class LocalModel(val label: String, val file: String, val sizeMb: Int, val note: String, val aheads: Int) {
    TINY("Tiny", "ggml-tiny.bin", 75, "Fastest, rough translation", 4),
    BASE("Base", "ggml-base.bin", 142, "Balanced", 6),
    SMALL("Small", "ggml-small.bin", 466, "Good quality, needs a fast phone", 8),
    LARGE_TURBO("Large v3 Turbo", "ggml-large-v3-turbo-q5_0.bin", 547, "Most accurate, needs a recent flagship phone", 14);

    val url get() = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/$file"
}

enum class VrFormat(val label: String) {
    AUTO("Auto-detect"),
    FLAT("Normal video (big cinema screen)"),
    SBS("3D side-by-side"),
    TB("3D top-bottom"),
    SPHERE360("360° video"),
    SPHERE360_TB("360° 3D (top-bottom)"),
    HALF180_SBS("VR180 3D (side-by-side)"),
}
