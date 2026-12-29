package com.hwfee.english;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Looper;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.Scheduler;

import java.io.File;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
public class NativeAudioTickerTest {
    @Test public void nonSeekingWholeLessonTickStaysAt200msAndSeekOrBoundedRangeUsesAtMost25ms() {
        assertEquals(200, NativeAudioEngine.tickerDelayMs(false, false, false, 0, 0, 0, 1f));
        assertEquals(200, NativeAudioEngine.tickerDelayMs(true, false, false, 0, 0, 0, 1f));
        assertEquals(25, NativeAudioEngine.tickerDelayMs(false, false, true, 0, 0, 0, 1f));
        assertEquals(25, NativeAudioEngine.tickerDelayMs(true, true, true, 30000, 60000, 31000, 1f));
        assertEquals(25, NativeAudioEngine.tickerDelayMs(true, true, true, 0, 0, 0, 1f));
        long bounded = NativeAudioEngine.tickerDelayMs(false, false, false, 30000, 60000, 45000, 1.5f);
        assertTrue(bounded >= 1 && bounded <= 25);
        long seekingBounded = NativeAudioEngine.tickerDelayMs(false, false, true, 30000, 60000, 59000, 1f);
        assertTrue(seekingBounded >= 1 && seekingBounded <= 25);
    }

    private static final class StubDecoder extends MediaPlayer {
        OnSeekCompleteListener seekListener;
        @Override public void setAudioAttributes(AudioAttributes attributes) {}
        @Override public void setWakeMode(Context context, int mode) {}
        @Override public void setDataSource(String path) {}
        @Override public void setLooping(boolean looping) {}
        @Override public void setOnPreparedListener(OnPreparedListener listener) {}
        @Override public void setOnSeekCompleteListener(OnSeekCompleteListener listener) { seekListener = listener; }
        @Override public void setOnCompletionListener(OnCompletionListener listener) {}
        @Override public void setOnErrorListener(OnErrorListener listener) {}
        @Override public void prepareAsync() {}
        @Override public void release() {}
        @Override public int getCurrentPosition() { return 0; }
    }

    @LooperMode(LooperMode.Mode.LEGACY)
    @Test public void seekCompleteReschedulesTickerWhenPlayingWithoutDuplicateLoops() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        NativeAudioEngine engine = ReflectionHelpers.callConstructor(NativeAudioEngine.class,
                ReflectionHelpers.ClassParameter.from(Context.class, app));
        Looper originalLooper = ((android.os.Handler) ReflectionHelpers.getField(engine, "handler")).getLooper();
        Scheduler scheduler = Shadows.shadowOf(originalLooper).getScheduler();
        scheduler.pause();
        StubDecoder decoder = new StubDecoder();
        try {
            ReflectionHelpers.setField(engine, "decoderFactory", (NativeAudioEngine.DecoderFactory) () -> decoder);
            ReflectionHelpers.callInstanceMethod(engine, "openDecoder",
                    ReflectionHelpers.ClassParameter.from(File.class, new File(app.getCacheDir(), "unused.mp4")));
            scheduler.reset();
            scheduler.pause();

            Runnable ticker = ReflectionHelpers.getField(engine, "ticker");
            ReflectionHelpers.setField(engine, "prepared", true);
            ReflectionHelpers.setField(engine, "running", true);
            ReflectionHelpers.setField(engine, "rangeStart", 0L);
            ReflectionHelpers.setField(engine, "rangeEnd", 0L);
            assertNotNull(decoder.seekListener);

            int baseline = scheduler.size();
            decoder.seekListener.onSeekComplete(decoder);
            assertEquals("seek complete while playing must schedule exactly one ticker", baseline + 1, scheduler.size());

            decoder.seekListener.onSeekComplete(decoder);
            assertEquals("repeated seek callbacks must not duplicate the ticker loop", baseline + 1, scheduler.size());

            // Run the scheduled ticker once: it must re-post itself at most once, never spawning parallel loops.
            scheduler.advanceBy(0);
            assertEquals(1, scheduler.size());

            ((android.os.Handler) ReflectionHelpers.getField(engine, "handler")).removeCallbacks(ticker);
            ReflectionHelpers.setField(engine, "running", false);
            scheduler.reset();
            scheduler.pause();
            int pausedBaseline = scheduler.size();
            decoder.seekListener.onSeekComplete(decoder);
            assertEquals(pausedBaseline, scheduler.size());
        } finally {
            scheduler.reset();
            scheduler.unPause();
            ((android.os.Handler) ReflectionHelpers.getField(engine, "handler")).removeCallbacks(
                    (Runnable) ReflectionHelpers.getField(engine, "ticker"));
            originalLooper.quitSafely();
        }
    }
}
