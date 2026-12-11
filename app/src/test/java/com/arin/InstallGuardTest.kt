package com.arin

import com.arin.design.emphasisEnd
import com.arin.llm.ThinkFilter
import com.arin.terminal.AdbGuard
import com.arin.terminal.DeviceTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phone installs stop after 2 failed tries; signed APKs are found for the Downloads copy. */
class AdbGuardTest {
    @Test fun recognisesInstallAndAdbCommands() {
        assertEquals("install", AdbGuard.kind("adb -s 127.0.0.1:4000 install -r -t /root/files/app.apk"))
        assertEquals("install", AdbGuard.kind("cd /root && adb install-multiple base.apk split.apk"))
        assertEquals("install", AdbGuard.kind("pm install /sdcard/Download/x.apk"))
        assertEquals("pair", AdbGuard.kind("adb pair 127.0.0.1:37000 123456"))
        assertEquals("connect", AdbGuard.kind("adb connect 127.0.0.1:41000"))
        assertEquals("devices", AdbGuard.kind("adb devices -l"))
        assertNull(AdbGuard.kind("apt-get install -y adb"))
        assertNull(AdbGuard.kind("ls /root/files"))
    }

    @Test fun stopsAfterTwoFailedTriesEvenAfterEdits() {
        val g = AdbGuard()
        val cmd = "adb install -r /root/a.apk"
        assertNull(g.check(cmd))
        assertFalse(g.record(cmd, 1, "adb: no devices/emulators found"))
        assertNull(g.check(cmd))
        assertTrue("the second failure reaches the cap", g.record("adb connect 127.0.0.1:5555", 0, "failed to connect to 127.0.0.1:5555"))
        assertNotNull(g.check(cmd))
        assertNotNull(g.check("adb pair 127.0.0.1:1 111111"))
        assertNull("other commands still run", g.check("sed -i 's/a/b/' x.smali"))
        assertTrue(g.exhausted)
    }

    @Test fun anEmptyDeviceListIsAFailure() {
        assertTrue(AdbGuard.noDevice("devices", "List of devices attached\n\n"))
        assertFalse(AdbGuard.noDevice("devices", "List of devices attached\n127.0.0.1:37000\tdevice product:x model:y\n"))
        assertTrue(AdbGuard.noDevice("devices", "List of devices attached\n127.0.0.1:37000\toffline\n"))
    }

    @Test fun successDoesNotCount() {
        val g = AdbGuard()
        repeat(5) { assertFalse(g.record("adb install -r a.apk", 0, "Performing Streamed Install\nSuccess")) }
        assertNull(g.check("adb install -r a.apk"))
    }

    @Test fun findsApkPaths() {
        assertEquals(listOf("/root/files/out/app-signed.apk"), AdbGuard.apkArgs("adb install -r -t '/root/files/out/app-signed.apk'"))
        assertEquals(listOf("build/app.apk"), AdbGuard.apkArgs("adb install build/app.apk && echo ok"))
        assertEquals(listOf("/root/projects/x/app/build/outputs/apk/debug/app-debug.apk"),
            AdbGuard.printedApks("BUILD SUCCESSFUL\nARIN_APK=/root/projects/x/app/build/outputs/apk/debug/app-debug.apk\n"))
        assertEquals("REA's JSON writes / as \\/", listOf("/root/files/rea/castle/dist/castle.apk"),
            AdbGuard.printedApks("{\"output\":\"\\/root\\/files\\/rea\\/castle\\/dist\\/castle.apk\"}"))
        assertTrue(AdbGuard.signs("bash /root/.arin/rebuild-sign.sh /root/files/rea/castle"))
        assertTrue(AdbGuard.signs("apksigner sign --ks k.jks out.apk"))
        assertTrue(AdbGuard.signs("./gradlew assembleDebug"))
        assertFalse(AdbGuard.signs("ls *.apk"))
        assertTrue("rebuilding an attached APK", AdbGuard.repacks("bash /root/.arin/rebuild-sign.sh /root/files/rea/castle"))
        assertFalse("a source build is not a repack", AdbGuard.repacks("./gradlew assembleDebug"))
        assertFalse(AdbGuard.repacks("arin-build /root/projects/app"))
    }

    @Test fun installFailureIsItsOwnResult() =
        assertEquals(DeviceTest.Kind.INSTALL_FAILED, DeviceTest.parse("ARIN_RESULT INSTALL_FAILED The APK wouldn't install after 2 tries: x").kind)
}

/** The chat renderer and the reasoning filter never drop parts of tags, names or attributes. */
class StreamTextTest {
    private fun italic(t: String): String? = t.indexOfFirst { it == '_' || it == '*' }.takeIf { it >= 0 }
        ?.let { i -> emphasisEnd(t, i).takeIf { it > 0 }?.let { t.substring(i + 1, it) } }

    @Test fun underscoresInNamesAndAttributesAreText() {
        assertNull(italic("""<string name="app_name_1">Arin</string>"""))
        assertNull(italic("""<item id="_1">x</item> and more _text_"""))
        assertNull(italic("snake_case_name"))
        assertNull(italic("a * b * c"))
    }

    @Test fun realEmphasisStillWorks() {
        assertEquals("real italic", italic("this is _real italic_ here"))
        assertEquals("emph", italic("*emph* text"))
    }

    @Test fun reasoningTagWithAttributesIsRemovedWhole() {
        val f = ThinkFilter("test-model-attrs")
        val parts = f.feed("<think id=\"_") + f.feed("1\">secret plan</think>Answer") + f.flush()
        val text = parts.filter { !it.first }.joinToString("") { it.second }
        val thought = parts.filter { it.first }.joinToString("") { it.second }
        assertEquals("Answer", text)
        assertEquals("secret plan", thought)
    }

    @Test fun otherTagsPassThroughUnchanged() {
        val f = ThinkFilter("test-model-other")
        val parts = f.feed("Use <string name=\"a_1\">") + f.feed("x</string>") + f.flush()
        assertEquals("Use <string name=\"a_1\">x</string>", parts.joinToString("") { it.second })
        assertTrue(parts.none { it.first })
    }

    @Test fun cleanRemovesAttributeTags() =
        assertEquals("Answer", ThinkFilter.clean("<think id=\"_1\">plan</think>Answer"))
}

/** Tool calls in a model's own format (DeepSeek DSML, Qwen) still run, and never show as text. */
class WireCallTest {
    private val dsml = "178 classes are missing. Let me confirm exactly.\n<｜DSML｜function_calls>\n<｜DSML｜invoke name=\"run\">\n" +
        "<｜DSML｜parameter name=\"command\" string=\"true\">find /root/files/rea/app -name '*.smali' | wc -l</｜DSML｜parameter>\n" +
        "</｜DSML｜invoke>\n</｜DSML｜function_calls>"

    @Test fun dsmlRunCommandIsRead() =
        assertEquals("find /root/files/rea/app -name '*.smali' | wc -l", com.arin.llm.Prompt.command(dsml))

    @Test fun asciiBarsAndOtherNamesWork() {
        assertEquals("ls -la /root", com.arin.llm.Prompt.command("<|DSML|invoke name=\"bash\"><|DSML|parameter name=\"cmd\">ls -la /root</|DSML|parameter></|DSML|invoke>"))
        assertEquals("echo hi", com.arin.llm.Prompt.command("<function=execute_command>\n<parameter=command>\necho hi\n</parameter>\n</function>"))
    }

    @Test fun noMarkerIsShown() {
        val shown = com.arin.llm.Prompt.clean(dsml)
        assertEquals("178 classes are missing. Let me confirm exactly.", shown.trim())
        assertEquals("Let me check.", com.arin.llm.Prompt.clean("Let me check. ｜DSML｜ parameter>").trim())
    }

    @Test fun unreadCallsAreNoticed() {
        assertTrue(com.arin.llm.Prompt.hasUnreadToolCall("text ｜DSML｜ parameter>"))
        assertFalse(com.arin.llm.Prompt.hasUnreadToolCall("All done. **Summary — what I did:** fixed it."))
    }

    @Test fun signOffIsNotUnfinished() {
        assertFalse(com.arin.llm.Prompt.looksUnfinished("Everything is fixed and tested. Let me know if you want more changes."))
        assertTrue(com.arin.llm.Prompt.looksUnfinished("178 classes are missing. Let me confirm exactly."))
    }
}

/** A Web AI answer's code blocks are found whole and checked before they're applied. */
class WebPatchTest {
    private val answer = "Here is the fix.\n\nFile: smali/com/x/Main.smali\n```smali\n.class public Lcom/x/Main;\n.super Ljava/lang/Object;\n" +
        ".method public run()V\n    return-void\n.end method\n```\n\nAnd res/values/strings.xml:\n```xml\n<resources>\n  <string name=\"app_name_1\">X</string>\n</resources>\n```\n" +
        "\n```smali\n.method public cut()V\n    return-void\n```\n"

    @Test fun findsEveryBlockWithItsTarget() {
        val b = com.arin.webai.WebPatch.blocks(answer)
        assertEquals(3, b.size)
        assertEquals("smali/com/x/Main.smali", b[0].target)
        assertEquals("res/values/strings.xml", b[1].target)
        assertTrue(b[1].code.contains("app_name_1"))
    }

    @Test fun checksEachBlock() {
        val b = com.arin.webai.WebPatch.blocks(answer)
        assertNull(b[0].problem)
        assertNull(b[1].problem)
        assertNotNull("a cut-off method is caught", b[2].problem)
        assertNotNull(com.arin.webai.WebPatch.check("xml", null, "<a><b></a>"))
    }
}

/** Plain questions are answered directly; requests to do something are tasks. */
class QuickQuestionTest {
    private fun q(t: String, att: Boolean = false) = com.arin.llm.Prompt.isQuickQuestion(t, att)

    @Test fun questionsAreQuick() {
        assertTrue(q("is the apk ready"))
        assertTrue(q("Is the APK ready?"))
        assertTrue(q("what did you change?"))
        assertTrue(q("did the rebuild work?"))
        assertTrue(q("where is the apk saved?"))
    }

    @Test fun tasksAreNot() {
        assertFalse(q("fix the smali error in Dump.smali and rebuild"))
        assertFalse(q("can you fix the crash?"))
        assertFalse(q("rebuild it"))
        assertFalse(q("Change the app name to Journey"))
        assertFalse(q("is this apk safe?", att = true))
        assertFalse(q("carry on"))
        assertFalse(q("what " + "x".repeat(200) + "?"))
    }

    // Owner's rule: asking for the last answer again in plain English must never start the work over.
    @Test fun plainEnglishRequestsAreQuick() {
        assertTrue(q("reply to me in plain english"))
        assertTrue(q("Explain that in simple words"))
        assertTrue(q("I didn't understand, say it again simply"))
        assertTrue(q("tell me in plain English what you found"))
        assertTrue(q("write it in plain english"))
        assertFalse(q("fix it and explain in plain english"))
        assertFalse(q("change the app language to plain English"))
        assertFalse(q("build the app in a simple way"))
    }

    // Web AI (owner's rule, 2026-12-04): "fix it" on the earlier work is not a new start; asking for something new is.
    @Test fun fixItFollowUpsAreNotANewStart() {
        val f = { t: String -> com.arin.llm.Prompt.isFollowUpFix(t, earlierWork = true) }
        assertTrue(f("fix it"))
        assertTrue(f("Fix it however the app shouldnwork as ibrequested..and then build"))
        assertTrue(f("try again"))
        assertTrue(f("it still fails"))
        assertTrue(f("the build failed, fix the errors"))
        assertTrue(f("still getting the same error"))
        assertTrue(f("continue"))
        assertFalse(f("fix it and add a logout button"))
        assertFalse(f("change the logo of the app"))
        assertFalse(f("fix the login screen so it remembers me"))
        assertFalse(com.arin.llm.Prompt.isFollowUpFix("fix it", earlierWork = false))
    }

    @Test fun aDeclinedWebAnswerIsSpotted() {
        assertTrue(com.arin.webai.WebAsk.looksRefused("I'm sorry, but I can't help with that.", hasCode = false))
        assertTrue(com.arin.webai.WebAsk.looksRefused("I can't assist with this request.", hasCode = false))
        assertFalse(com.arin.webai.WebAsk.looksRefused("Use a spoon: scoop the food and bring it to your mouth.", hasCode = false))
        assertFalse(com.arin.webai.WebAsk.looksRefused("I can't see your files, but here is the fix:", hasCode = true))
    }

    // Error doctor (owner's request, 2026-12-04): a library the code imports but the project lacks is found and added.
    @Test fun missingLibrariesAreFound() {
        val files = mapOf("app/src/main/java/a/LookStore.kt" to "package a\nimport androidx.datastore.preferences.preferencesDataStore\nimport androidx.datastore.preferences.core.edit\n")
        val need = com.arin.builder.KotlinLibraries.needed(files, setOf("androidx.core:core-ktx"))
        assertTrue(need.any { it.startsWith("androidx.datastore:datastore-preferences:") })
        assertTrue(com.arin.builder.KotlinLibraries.needed(files, setOf("androidx.datastore:datastore-preferences")).isEmpty())
        val g = com.arin.builder.KotlinLibraries.addToGradle("android {}\ndependencies {\n    implementation(\"x:y:1\")\n}\n", listOf("androidx.datastore:datastore-preferences:1.1.7"), kts = true)!!
        assertTrue(g.contains("implementation(\"androidx.datastore:datastore-preferences:1.1.7\")"))
        assertTrue("androidx.datastore:datastore-preferences" in com.arin.builder.KotlinLibraries.inGradle(g))
    }

    @Test fun dataStoreImportsAreAdded() {
        val text = "package a\n\nval Context.dataStore by preferencesDataStore(name = \"s\")\nval K = stringPreferencesKey(\"k\")\n"
        val (out, _) = com.arin.builder.KotlinImports.fix("a/LookStore.kt", text, emptySet())
        assertTrue(out.contains("import androidx.datastore.preferences.preferencesDataStore"))
        assertTrue(out.contains("import androidx.datastore.preferences.core.stringPreferencesKey"))
        val prefs = "package a\nfun f(p: android.content.SharedPreferences) { p.edit { putString(\"a\", \"b\") } }\n"
        assertFalse(com.arin.builder.KotlinImports.fix("a/P.kt", prefs, emptySet(), setOf("edit")).first.contains("androidx.datastore"))
    }

    // Owner's rule (2026-12-04): with Helper Mode off, the Web AI only when the owner asks for it in words (or Ask web is on).
    @Test fun ownerAskingForTheWebAiIsSeen() {
        assertTrue(com.arin.llm.Prompt.asksWebAi("ask the web AI how to fix this", emptyList()))
        assertTrue(com.arin.llm.Prompt.asksWebAi("check with ChatGPT first", listOf("ChatGPT")))
        assertFalse(com.arin.llm.Prompt.asksWebAi("fix the login screen", listOf("ChatGPT")))
    }
}
