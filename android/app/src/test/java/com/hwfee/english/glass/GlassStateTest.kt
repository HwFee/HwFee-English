package com.hwfee.english.glass

import com.getcapacitor.JSObject
import com.getcapacitor.PluginCall
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class GlassStateTest {
    private class Call : PluginCall(null, "TabBar", "test", "setState", JSObject()) {
        var result: JSObject? = null
        override fun resolve(data: JSObject?) { result = data }
    }

    @After fun cleanup() { GlassState.plugin?.let { GlassState.detach(it) } }

    @Test fun destructionReleasesThePluginAndPendingAnimationCalls() {
        val owner = TabBarPlugin()
        GlassState.attach(owner)
        GlassState.hostInstalled = true
        val call = Call()
        GlassState.setHidden(true, call)
        assertNull(call.result)
        GlassState.detach(owner)
        assertNull(GlassState.plugin)
        assertFalse(GlassState.hostInstalled)
        assertEquals(false, call.result?.getBoolean("settled"))
    }

    @Test fun oldActivityDestructionCannotDetachItsReplacementOrResolveItsCalls() {
        val old = TabBarPlugin()
        GlassState.attach(old)
        val abandoned = Call()
        GlassState.setHidden(true, abandoned)
        val replacement = TabBarPlugin()
        GlassState.attach(replacement)
        assertEquals(false, abandoned.result?.getBoolean("settled"))
        GlassState.hostInstalled = true
        val pending = Call()
        GlassState.setHidden(true, pending)
        GlassState.detach(old)
        assertSame(replacement, GlassState.plugin)
        assertTrue(GlassState.hostInstalled)
        assertNull(pending.result)
        GlassState.chromeSettled(true)
        assertEquals(true, pending.result?.getBoolean("settled"))
    }

    @Test fun readerChromeFlagsResetOnAttachAndDetach() {
        val owner = TabBarPlugin()
        GlassState.attach(owner)
        GlassState.readerChromeVisible.value = true
        GlassState.readerCanShrink.value = false
        GlassState.readerCanGrow.value = false

        // A stale Activity's detach must leave the live plugin's reader chrome alone.
        GlassState.detach(TabBarPlugin())
        assertTrue(GlassState.readerChromeVisible.value)

        GlassState.attach(owner)
        assertFalse(GlassState.readerChromeVisible.value)
        assertTrue(GlassState.readerCanShrink.value)
        assertTrue(GlassState.readerCanGrow.value)

        GlassState.readerChromeVisible.value = true
        GlassState.readerCanShrink.value = false
        GlassState.readerCanGrow.value = false
        GlassState.detach(owner)
        assertFalse(GlassState.readerChromeVisible.value)
        assertTrue(GlassState.readerCanShrink.value)
        assertTrue(GlassState.readerCanGrow.value)
    }

    @Test fun darkModeUpdatesCleanly() {
        GlassState.updateDark(true)
        assertTrue(GlassState.isDark.value)
        GlassState.updateDark(false)
        assertFalse(GlassState.isDark.value)
    }

    @Test fun attachDoesNotResetRestoredSelectedTabToZero() {
        val owner = TabBarPlugin()
        GlassState.selected.intValue = 1
        GlassState.attach(owner)
        assertEquals(1, GlassState.selected.intValue)
    }

    @Test fun updateFontReusesSameFontFamilyInstanceWhenSelectionUnchanged() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        context.getSharedPreferences("hwfee-font", android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        GlassState.updateFont(context)
        val first = GlassState.fontFamily.value
        GlassState.updateFont(context)
        assertSame(first, GlassState.fontFamily.value)
    }

    @Test fun miniPlayerAndToastResetOnAttachAndDetach() {
        val owner = TabBarPlugin()
        GlassState.attach(owner)
        GlassMiniPlayerState.state.value = MiniPlayerSnapshot(visible = true, title = "Lesson")
        GlassToastState.state.value = ToastSnapshot(visible = true, message = "Saved")
        // Stale detach must not reset live plugin state.
        GlassState.detach(TabBarPlugin())
        assertTrue(GlassMiniPlayerState.state.value.visible)
        assertTrue(GlassToastState.state.value.visible)
        GlassState.detach(owner)
        assertFalse(GlassMiniPlayerState.state.value.visible)
        assertFalse(GlassToastState.state.value.visible)
    }

    @Test fun firstPaintReadyResetsOnAttachAndDetachAndTabPersistsOnlyListenOrRead() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        context.getSharedPreferences("hwfee-shell", android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        assertEquals(0, GlassState.restoreTabIndex(context))
        GlassState.persistTab(context, "read")
        assertEquals(1, GlassState.restoreTabIndex(context))
        GlassState.persistTab(context, "settings")
        assertEquals(1, GlassState.restoreTabIndex(context))
        GlassState.persistTab(context, "listen")
        assertEquals(0, GlassState.restoreTabIndex(context))

        val owner = TabBarPlugin()
        GlassState.attach(owner)
        assertFalse(GlassState.firstPaintReady)
        GlassState.markFirstPaintReady()
        assertTrue(GlassState.firstPaintReady)
        GlassState.detach(TabBarPlugin())
        assertTrue(GlassState.firstPaintReady)
        GlassState.detach(owner)
        assertFalse(GlassState.firstPaintReady)
    }

    @Test fun sameFrameHiddenRoundTripResolvesSecondCallerAndBumpsSequenceForObservers() {
        val owner = TabBarPlugin()
        GlassState.attach(owner)
        val seqAtAttach = GlassState.hiddenSeq.intValue

        val first = Call()
        GlassState.setHidden(true, first)
        assertNull(first.result)
        assertEquals(seqAtAttach + 1, GlassState.hiddenSeq.intValue)

        val second = Call()
        GlassState.setHidden(false, second)
        assertEquals(false, first.result?.getBoolean("settled"))
        assertEquals(seqAtAttach + 2, GlassState.hiddenSeq.intValue)
        assertNull(second.result)

        val observedPair = GlassState.hidden.value to GlassState.hiddenSeq.intValue
        assertEquals(Pair(false, seqAtAttach + 2), observedPair)
        GlassState.chromeSettled(observedPair.first)
        assertEquals(true, second.result?.getBoolean("settled"))
    }
}
