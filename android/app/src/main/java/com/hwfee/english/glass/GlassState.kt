package com.hwfee.english.glass

import android.content.Context
import android.graphics.Typeface
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.text.font.FontFamily
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.hwfee.english.Appearance
import com.hwfee.english.SystemFontsCatalog
import java.util.concurrent.Executors

/** Compose-side mirror of the tab state the shell pushes through the plugin. */
object GlassState {
    val selected = mutableIntStateOf(0)
    val hidden = mutableStateOf(false)
    val hiddenSeq = mutableIntStateOf(0)
    @Volatile var hostInstalled = false
    @Volatile var firstPaintReady = false
    val importBusy = mutableStateOf(false)
    val refreshBusy = mutableStateOf(false)
    val readerChromeVisible = mutableStateOf(false)
    val readerCanShrink = mutableStateOf(true)
    val readerCanGrow = mutableStateOf(true)
    val isDark = mutableStateOf(false)
    val fontFamily = mutableStateOf<FontFamily>(FontFamily.Default)
    @Volatile private var lastTypeface: Typeface? = null
    @Volatile private var lastFontFamily: FontFamily = FontFamily.Default
    private var settledHidden: Boolean? = false
    private val waiting = mutableListOf<PluginCall>()
    var plugin: TabBarPlugin? = null
    /** Real navigation-bar bottom inset in physical px, fed by the insets listener. */
    val navInsetPx = mutableFloatStateOf(0f)

    val tabs = arrayOf("listen", "read", "settings")

    private const val SHELL_PREFS = "hwfee-shell"
    private const val LAST_TAB_KEY = "lastTab"

    @JvmStatic
    fun persistTab(context: Context, tab: String) {
        if (tab != "listen" && tab != "read") return
        val prefs = context.getSharedPreferences(SHELL_PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(LAST_TAB_KEY, null) != tab) {
            prefs.edit().putString(LAST_TAB_KEY, tab).apply()
        }
    }

    @JvmStatic
    fun restoreTabIndex(context: Context): Int {
        val saved = context.getSharedPreferences(SHELL_PREFS, Context.MODE_PRIVATE)
            .getString(LAST_TAB_KEY, "listen")
        return if (saved == "read") 1 else 0
    }

    @JvmStatic
    fun markFirstPaintReady() {
        firstPaintReady = true
    }

    fun onTab(index: Int) {
        if (hidden.value) return
        plugin?.onUserTab(index)
    }

    fun attach(owner: TabBarPlugin) {
        finishWaiting(false)
        plugin = owner
        hidden.value = false
        hiddenSeq.intValue++
        settledHidden = false
        firstPaintReady = false
        importBusy.value = false
        refreshBusy.value = false
        readerChromeVisible.value = false
        readerCanShrink.value = true
        readerCanGrow.value = true
        GlassMiniPlayerState.reset()
        GlassToastState.reset()
    }

    fun detach(owner: TabBarPlugin) {
        // A destroyed Activity must not detach its replacement's plugin.
        if (plugin !== owner) return
        finishWaiting(false)
        plugin = null
        hostInstalled = false
        firstPaintReady = false
        navInsetPx.floatValue = 0f
        settledHidden = null
        readerChromeVisible.value = false
        readerCanShrink.value = true
        readerCanGrow.value = true
        GlassMiniPlayerState.reset()
        GlassToastState.reset()
    }

    private fun finishWaiting(settled: Boolean) {
        val calls = waiting.toList()
        waiting.clear()
        calls.forEach { it.resolve(JSObject().put("settled", settled)) }
    }

    @JvmStatic
    fun updateDark(dark: Boolean) {
        isDark.value = dark
    }

    @JvmStatic
    @Synchronized
    fun updateFont(context: Context) {
        val option = SystemFontsCatalog.getSelected(context)
        val typeface = SystemFontsCatalog.resolveTypeface(option)
        val nextFamily = if (typeface == lastTypeface) {
            lastFontFamily
        } else if (option.id == SystemFontsCatalog.DEFAULT_ID || typeface === Typeface.DEFAULT) {
            FontFamily.Default
        } else {
            FontFamily(typeface)
        }
        lastTypeface = typeface
        lastFontFamily = nextFamily
        if (fontFamily.value !== nextFamily) fontFamily.value = nextFamily
    }

    fun updateNavigationInset(bottom: Int) {
        val next = bottom.coerceAtLeast(0).toFloat()
        if (navInsetPx.floatValue == next) return
        navInsetPx.floatValue = next
        plugin?.onMetricsChanged()
    }

    fun setHidden(value: Boolean, call: PluginCall) {
        if (hidden.value != value) {
            finishWaiting(false)
            settledHidden = null
        }
        hidden.value = value
        hiddenSeq.intValue++
        if (settledHidden == value) call.resolve(JSObject().put("settled", true))
        else waiting.add(call)
    }

    fun chromeSettled(value: Boolean) {
        if (hidden.value != value) return
        settledHidden = value
        finishWaiting(true)
    }
}

@CapacitorPlugin(name = "TabBar")
class TabBarPlugin : Plugin() {
    @Volatile private var destroyed = false
    private val fontExecutor = Executors.newSingleThreadExecutor()

    override fun load() {
        activity.runOnUiThread {
            if (!destroyed) {
                GlassState.attach(this)
                GlassState.selected.intValue = GlassState.restoreTabIndex(context)
                GlassState.updateFont(context)
            }
        }
    }

    override fun handleOnDestroy() {
        destroyed = true
        fontExecutor.shutdownNow()
        activity.runOnUiThread { GlassState.detach(this) }
        super.handleOnDestroy()
    }

    fun onAction() {
        if (GlassState.hidden.value) return
        val index = GlassState.selected.intValue
        if (index < 2) notifyListeners("actionPressed",
            JSObject().put("action", if (index == 0) "import" else "refresh"))
    }

    /** User tapped or dragged to a tab inside the Compose bar. */
    fun onUserTab(index: Int) {
        GlassState.selected.intValue = index
        val tab = GlassState.tabs[index]
        GlassState.persistTab(context, tab)
        notifyListeners("tabSelected", JSObject().put("tab", tab))
    }

    @PluginMethod
    fun markReady(call: PluginCall) {
        GlassState.markFirstPaintReady()
        call.resolve()
    }

    @PluginMethod
    fun setState(call: PluginCall) {
        activity.runOnUiThread {
            if (destroyed || GlassState.plugin !== this) {
                call.reject("底栏已关闭")
                return@runOnUiThread
            }
            val tab = call.getString("tab")
            if (tab != null) {
                GlassState.selected.intValue = GlassState.tabs.indexOf(tab).coerceAtLeast(0)
                GlassState.persistTab(context, tab)
            }
            call.getBoolean("importBusy")?.let { GlassState.importBusy.value = it }
            call.getBoolean("refreshBusy")?.let { GlassState.refreshBusy.value = it }
            val hidden = call.getBoolean("hidden")
            if (hidden == null) call.resolve()
            else GlassState.setHidden(hidden, call)
        }
    }

    fun onReaderChromeAction(action: String) {
        if (!GlassState.readerChromeVisible.value) return
        notifyListeners("readerChromeAction", JSObject().put("action", action))
    }

    @PluginMethod
    fun setReaderChrome(call: PluginCall) {
        activity.runOnUiThread {
            if (destroyed || GlassState.plugin !== this) {
                call.reject("底栏已关闭")
                return@runOnUiThread
            }
            call.getBoolean("visible")?.let { GlassState.readerChromeVisible.value = it }
            call.getBoolean("canShrink")?.let { GlassState.readerCanShrink.value = it }
            call.getBoolean("canGrow")?.let { GlassState.readerCanGrow.value = it }
            call.resolve()
        }
    }

    fun onMiniPlayerAction(action: String) {
        if (!GlassMiniPlayerState.state.value.visible) return
        notifyListeners("miniPlayerAction", JSObject().put("action", action))
    }

    @PluginMethod
    fun setMiniPlayer(call: PluginCall) {
        activity.runOnUiThread {
            if (destroyed || GlassState.plugin !== this) {
                call.reject("底栏已关闭")
                return@runOnUiThread
            }
            val visible = call.getBoolean("visible") ?: false
            if (!visible) {
                if (GlassMiniPlayerState.state.value.visible) GlassMiniPlayerState.reset()
                call.resolve()
                return@runOnUiThread
            }
            val progress = (call.getDouble("progress") ?: 0.0).toFloat().coerceIn(0f, 1f)
            val title = call.getString("title") ?: ""
            val subtitle = call.getString("subtitle") ?: ""
            val playing = call.getBoolean("playing") ?: false
            val coverLetter = call.getString("coverLetter") ?: "E"
            val artworkPath = call.getString("artwork") ?: call.getString("artworkPath") ?: ""
            val next = MiniPlayerSnapshot(
                visible = true,
                title = title,
                subtitle = subtitle,
                playing = playing,
                progress = progress,
                coverLetter = coverLetter,
                artworkPath = artworkPath,
            )
            if (GlassMiniPlayerState.state.value != next) {
                GlassMiniPlayerState.state.value = next
            }
            call.resolve()
        }
    }

    fun onToastAction(action: String) {
        if (!GlassToastState.state.value.visible) return
        notifyListeners("toastAction", JSObject().put("action", action))
    }

    @PluginMethod
    fun setToast(call: PluginCall) {
        activity.runOnUiThread {
            if (destroyed || GlassState.plugin !== this) {
                call.reject("底栏已关闭")
                return@runOnUiThread
            }
            val visible = call.getBoolean("visible") ?: false
            if (!visible) {
                val current = GlassToastState.state.value
                if (current.visible || current.hasUndo) {
                    GlassToastState.state.value = current.copy(visible = false, hasUndo = false)
                }
                call.resolve()
                return@runOnUiThread
            }
            val next = ToastSnapshot(
                visible = true,
                message = call.getString("message") ?: "",
                detail = call.getString("detail") ?: "",
                kind = call.getString("kind") ?: "info",
                hasUndo = call.getBoolean("hasUndo") ?: false,
                seq = call.getInt("seq") ?: (GlassToastState.state.value.seq + 1),
            )
            if (GlassToastState.state.value != next) {
                GlassToastState.state.value = next
            }
            call.resolve()
        }
    }

    @PluginMethod
    fun getAppearance(call: PluginCall) {
        val mode = Appearance.getMode(context)
        call.resolve(JSObject().put("mode", mode).put("dark", Appearance.isDark(context, mode)))
    }

    @PluginMethod
    fun setAppearance(call: PluginCall) {
        val mode = call.getString("mode")
        if (mode == null) {
            call.reject("Missing appearance mode")
            return
        }
        activity.runOnUiThread {
            try {
                Appearance.setMode(activity, mode)
                val dark = Appearance.isDark(activity, mode)
                GlassState.updateDark(dark)
                call.resolve(JSObject().put("mode", mode).put("dark", dark))
            } catch (error: IllegalArgumentException) {
                call.reject("Unknown appearance mode", error)
            }
        }
    }

    @PluginMethod
    fun getFont(call: PluginCall) {
        val appContext = context.applicationContext
        fontExecutor.execute {
            try {
                val options = SystemFontsCatalog.listFonts()
                val selected = SystemFontsCatalog.getSelected(appContext)
                val fonts = JSArray()
                for (opt in options) {
                    fonts.put(JSObject(opt.toJson().toString()))
                }
                val result = JSObject()
                    .put("selected", JSObject(selected.toJson().toString()))
                    .put("fonts", fonts)
                call.resolve(result)
            } catch (error: Exception) {
                call.reject("读取系统字体失败", error)
            }
        }
    }

    @PluginMethod
    fun setFont(call: PluginCall) {
        val id = call.getString("id")
        if (id.isNullOrEmpty()) {
            call.reject("Missing font id")
            return
        }
        val appContext = context.applicationContext
        fontExecutor.execute {
            try {
                val selected = SystemFontsCatalog.setSelected(appContext, id)
                val payload = JSObject().put("selected", JSObject(selected.toJson().toString()))
                activity.runOnUiThread {
                    if (!destroyed) GlassState.updateFont(appContext)
                    call.resolve(payload)
                }
            } catch (error: IllegalArgumentException) {
                call.reject("Unknown font id", error)
            } catch (error: Exception) {
                call.reject("设置字体失败", error)
            }
        }
    }

    @PluginMethod
    fun getMetrics(call: PluginCall) {
        activity.runOnUiThread { call.resolve(metrics()) }
    }

    fun onMetricsChanged() {
        if (!destroyed && GlassState.plugin === this) notifyListeners("metricsChanged", metrics())
    }

    private fun metrics(): JSObject {
        val density = context.resources.displayMetrics.density
        // CSS px from the viewport bottom to 8dp above the bar's top edge:
        // real nav inset (px) + 8dp bottom offset + bar 64dp + 8dp clearance.
        // Zero is valid (for example in landscape). Real insets arrive through
        // GlassHost's listener and are republished whenever navigation changes.
        val navInset = GlassState.navInsetPx.floatValue
        return JSObject().put("available", GlassState.hostInstalled)
            .put("reserve", (navInset + (8f + 64f + 8f) * density) / density)
            // The raw gesture-bar inset in CSS px: pages that draw their own bottom bar
            // (the lesson player's dock) clear it without guessing.
            .put("navInset", navInset / density)
    }
}
