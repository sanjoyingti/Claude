package com.arin.brain

import android.app.Activity
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.ViewModelProvider
import com.arin.MainActivity
import com.arin.chat.ChatViewModel

/**
 * Puts Arin's new look over Arin's own screen, without a change to that screen: this small provider starts with the app,
 * waits for MainActivity to open and lays one more view on top of it. "Classic Arin" hides that view again, and
 * everything Arin had before is there, exactly as it was.
 */
class BrainInit : ContentProvider() {
    override fun onCreate(): Boolean {
        val app = context?.applicationContext as? Application ?: return true
        Prefs.load(app)
        Themes.load()
        Tr.load()
        wake()
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: Activity) {
                if (a is MainActivity) Nav.activity = java.lang.ref.WeakReference(a)
                if (a is MainActivity) runCatching { lay(a) }.onFailure { android.util.Log.e("Arin", "The new look could not open", it) }
            }
            override fun onActivityResumed(a: Activity) { if (a is MainActivity) { Nav.activity = java.lang.ref.WeakReference(a); Overlay.sync(a) } }
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStopped(a: Activity) { if (a is MainActivity) Talk.saveAll() }
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
        return true
    }

    /**
     * Everything that keeps the state of the screens in one place is made here, before the first page is drawn. If one were made by
     * the AI's thread while a page is being drawn, the page would meet a state that is newer than itself, and Android closes the app.
     */
    private fun wake() = listOf(Nav, Overlay, Engine, Hands, Talk, Terms, Runs, Editor, Diffs, Web, Files, Notes, Teams, Skills, Plugins, Slash, MiniApps, Tr, Pc, Kits, ThemeMaker, Vault, Dictate, Reader, FloatService).size

    @Suppress("DEPRECATION")
    private fun keep(v: ComposeView) { v.consumeWindowInsets = false }

    private fun lay(a: MainActivity) {
        val content = a.findViewById<ViewGroup>(android.R.id.content) ?: return
        if (content.findViewWithTag<View>(TAG) != null) return
        // Arin's own screen takes the keyboard's and the bars' sizes for itself; the view on top needs them as well.
        val old = content.getChildAt(0)
        if (old is ComposeView) keep(old)
        Overlay.attach(a)
        val vm = ViewModelProvider(a)[ChatViewModel::class.java]
        val view = ComposeView(a).apply {
            tag = TAG
            isClickable = false
            setContent { BrainRoot(vm) }
        }
        a.addContentView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?): Int = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?): Int = 0

    private companion object { const val TAG = "arin-new-look" }
}
