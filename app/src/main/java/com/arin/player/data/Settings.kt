package com.arin.player.data

import android.content.Context
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

class Settings(context: Context) {
    private val p = context.applicationContext.getSharedPreferences("arin_player", Context.MODE_PRIVATE)

    var mode by enum("mode", EngineMode.AUTO, EngineMode::valueOf)
    var provider by enum("provider", CloudProvider.GROQ, CloudProvider::valueOf)
    var cfAccountId by text("cf_account")
    var cfToken by text("cf_token")
    var localModel by enum("local_model", LocalModel.BASE, LocalModel::valueOf)
    var subtitleSizeSp by float("sub_size", 20f)
    var defaultLanguage by text("spoken_lang", "auto")
    var vrFormat by enum("vr_format", VrFormat.AUTO, VrFormat::valueOf)
    var vrScreenScale by float("vr_screen", 1f)
    var vrIpdMm by float("vr_ipd", 63f)
    var vrScreenPitch by float("vr_pitch", 0f)
    var vrLensCorrection by flag("vr_lens", true)
    var vrTiltSeek by flag("vr_tilt", true)
    var vrVolumeKeys by flag("vr_volkeys", true)
    var vrVoice by flag("vr_voice", false)
    var showLanguageTag by flag("lang_tag", true)
    var ytdlpUpdated: Long
        get() = p.getLong("ytdlp_updated", 0L)
        set(v) = p.edit().putLong("ytdlp_updated", v).apply()

    fun apiKey(provider: CloudProvider = this.provider): String = p.getString("key_${provider.name}", "")!!.trim()
    fun setApiKey(provider: CloudProvider, key: String) = p.edit().putString("key_${provider.name}", key.trim()).apply()

    var recentUrls: List<String>
        get() = p.getString("recent_urls", "")!!.split('\n').filter { it.isNotBlank() }
        set(v) = p.edit().putString("recent_urls", v.take(8).joinToString("\n")).apply()

    fun addRecentUrl(url: String) {
        recentUrls = listOf(url) + recentUrls.filter { it != url }
    }

    fun videoLanguage(videoId: String): String = p.getString("vlang_${videoId.hashCode()}", null) ?: defaultLanguage
    fun setVideoLanguage(videoId: String, code: String) = p.edit().putString("vlang_${videoId.hashCode()}", code).apply()

    private fun <E : Enum<E>> enum(key: String, default: E, parse: (String) -> E) = object : ReadWriteProperty<Any?, E> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) =
            runCatching { parse(p.getString(key, null)!!) }.getOrDefault(default)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: E) = p.edit().putString(key, value.name).apply()
    }

    private fun text(key: String, default: String = "") = object : ReadWriteProperty<Any?, String> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = p.getString(key, default)!!.trim()
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: String) = p.edit().putString(key, value.trim()).apply()
    }

    private fun float(key: String, default: Float) = object : ReadWriteProperty<Any?, Float> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = p.getFloat(key, default)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Float) = p.edit().putFloat(key, value).apply()
    }

    private fun flag(key: String, default: Boolean) = object : ReadWriteProperty<Any?, Boolean> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = p.getBoolean(key, default)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Boolean) = p.edit().putBoolean(key, value).apply()
    }
}
