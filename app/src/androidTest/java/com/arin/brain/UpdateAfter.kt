package com.arin.brain

import android.graphics.Bitmap
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.arin.MainActivity
import com.arin.data.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** After the new version was installed over 414: is everything that was in 414 still there, and does the new look see it? */
@RunWith(AndroidJUnit4::class)
class UpdateAfter {
    @Test fun all() {
        val ins = InstrumentationRegistry.getInstrumentation(); val c = ins.targetContext; val out = File(c.filesDir, "update-check.txt").apply { delete() }; var bad = 0
        fun check(n: String, ok: Boolean, more: String = "") { if (!ok) bad++; out.appendText((if (ok) "ok   " else "BAD  ") + n + (if (more.isBlank()) "" else "  [$more]") + "\n") }
        fun shot(n: String) { runCatching { val b = ins.uiAutomation.takeScreenshot(); File(c.filesDir, "$n.jpg").outputStream().use { Bitmap.createScaledBitmap(b, b.width / 2, b.height / 2, true).compress(Bitmap.CompressFormat.JPEG, 88, it) } } }
        ActivityScenario.launch(MainActivity::class.java).use {
            Thread.sleep(9000); shot("up-new"); val s = Settings(c); val a = s.savedApis.firstOrNull()
            check("version", c.packageManager.getPackageInfo(c.packageName, 0).let { "${it.versionName} (${it.longVersionCode})" }.also { v -> out.appendText("     $v\n") }.contains("419"))
            check("the saved API", a?.name == "My own API" && a.model == "deepseek-v4.1-flash", a.toString()); check("its key", a != null && s.apiKey(a) == "key-of-the-owner-123"); check("the GitHub token", s.secret("GITHUB") == "token-of-the-owner-456")
            check("the chats", ChatStore(c).list().map { it.title }.toSet() == setOf("My old chat", "Pinned one"), ChatStore(c).list().joinToString { it.title }); check("what was said", ChatStore(c).load("old1")?.messages?.last()?.text == "I will remember 4711.")
            check("the new look uses the same API", runBlocking { Engine.apis().any { it.name == "My own API" && it.key == "key-of-the-owner-123" } && Engine.brain().first?.name == "My own API" }, Engine.brain().first?.name.orEmpty() + " " + Engine.brain().second)
            ins.runOnMainSync { Prefs.look = "classic"; Nav.activity.get()?.let(Overlay::sync) }; Thread.sleep(5000); shot("up-classic"); ins.runOnMainSync { Prefs.look = "new"; Nav.activity.get()?.let(Overlay::sync) }; Thread.sleep(1500)
        }
        out.appendText("=== $bad bad\n"); check("everything", bad == 0)
    }
}
