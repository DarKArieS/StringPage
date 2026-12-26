@file:OptIn(kotlin.contracts.ExperimentalContracts::class, ExperimentalUnsignedTypes::class)

package com.stringpage.app

import alphaTab.synth.IExternalMediaSynthOutput
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

class EmbeddedAudioLifecycleTest {
    private val instrument=InstrumentationRegistry.getInstrumentation()
    private fun <T> ui(action: () -> T): T {
        val value=AtomicReference<T>();instrument.runOnMainSync { value.set(action()) };return value.get()
    }
    private fun waitUntil(timeoutMs: Long, done: () -> Boolean) {
        val deadline=SystemClock.uptimeMillis()+timeoutMs
        while(!done() && SystemClock.uptimeMillis()<deadline) SystemClock.sleep(20)
    }

    /** A silent 16 kHz mono recording, which loading converts like any other source. */
    private fun recording(seconds: Int): File {
        val file=File.createTempFile("embedded-test-",".wav",instrument.targetContext.cacheDir)
        val samples=16000*seconds;val bytes=ByteBuffer.allocate(44+samples*2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36+samples*2).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(samples*2)
        file.writeBytes(bytes.array())
        return file
    }

    private class Player(val audio: EmbeddedAudio, val error: AtomicReference<Throwable>)

    private fun loaded(file: File, offsetMs: Int = 0): Player {
        val ready=AtomicBoolean(false);val error=AtomicReference<Throwable>()
        val audio=ui { EmbeddedAudio { error.set(it) }.also { it.load(file,offsetMs) { ready.set(true) } } }
        waitUntil(10000) { ready.get() || error.get()!=null }
        assertNull(error.get());assertTrue(ready.get())
        return Player(audio,error)
    }

    private fun output(position: (Double) -> Unit) = Proxy.newProxyInstance(IExternalMediaSynthOutput::class.java.classLoader,
        arrayOf(IExternalMediaSynthOutput::class.java)) { _, method, args ->
        when(method.name) {
            "setHandler" -> null
            "updatePosition" -> { position(args!![0] as Double);null }
            else -> error("Unexpected output method ${method.name}")
        }
    } as IExternalMediaSynthOutput

    @Test fun decodingKeepsTheDurationAsStereoPcmBesideTheSourceUntilDeleted() {
        val file=recording(2)
        try {
            assertNull(RecordingPcm.ready(file))
            val pcm=RecordingPcm.decode(file)
            assertEquals(44+2*16000*4L,pcm.length())
            assertEquals(pcm,RecordingPcm.ready(file))
            assertEquals("A decoded file plays as it is",pcm,RecordingPcm.ready(pcm))
            RecordingPcm.stems(pcm).let { stems ->
                assertEquals(16000,stems.sampleRate);assertEquals(32000L,stems.frames);stems.close()
            }
            assertTrue("Closing the stems must keep the recording",pcm.exists())
            RecordingPcm.delete(file)
            assertFalse(file.exists());assertFalse(pcm.exists())
        } finally { RecordingPcm.delete(file) }
    }

    @Test fun aSecondLoadIsReadyAtOnceAndAReplacedLoadNeverReports() {
        val first=recording(2);val second=recording(2)
        val staleReady=AtomicBoolean(false);val ready=AtomicBoolean(false);val error=AtomicReference<Throwable>()
        val handler=ui { EmbeddedAudio { error.set(it) } }
        try {
            ui {
                handler.load(first) { staleReady.set(true) }
                handler.load(second) { ready.set(true) }
            }
            waitUntil(10000) { ready.get() || error.get()!=null }
            assertTrue(ready.get());assertNull(error.get())
            assertFalse(staleReady.get())
            ready.set(false)
            ui {
                handler.release()
                handler.load(second) { ready.set(true) }
            }
            waitUntil(2000) { ready.get() }
            assertTrue(ready.get())
            assertEquals(2000.0,ui { handler.backingTrackDuration },1.0)
        } finally { ui { handler.release() };RecordingPcm.delete(first);RecordingPcm.delete(second) }
    }

    @Test fun anUndecodableRecordingReportsTheFailure() {
        val file=File.createTempFile("broken-",".audio",instrument.targetContext.cacheDir)
        file.writeBytes(ByteArray(4096) { (it*31).toByte() })
        val ready=AtomicBoolean(false);val error=AtomicReference<Throwable>()
        val handler=ui { EmbeddedAudio { error.set(it) } }
        try {
            ui { handler.load(file) { ready.set(true) } }
            waitUntil(20000) { error.get()!=null }
            assertNotNull(error.get());assertFalse(ready.get())
            assertNull(RecordingPcm.ready(file))
        } finally { ui { handler.release() };RecordingPcm.delete(file) }
    }

    @Test fun loopingFromThePhysicalEndResumesWithoutAnotherPlayCommand() {
        val file=recording(1)
        val player=loaded(file);val handler=player.audio
        try {
            var ends=0;var resumed=false
            val output=output { position ->
                // AlphaSynth's looping completion path requests a seek;
                // it does not send another play command to the handler.
                if(position>=handler.backingTrackDuration) { ends++;handler.seekTo(0.0) }
                else if(ends>=1 && position in 250.0..800.0) resumed=true
            }
            ui { handler.output=output;handler.play() }
            waitUntil(8000) { ui { resumed } }
            ui { assertTrue("After $ends ends: position=${handler.currentPositionMs}",resumed) }
        } finally { ui { handler.release() };RecordingPcm.delete(file) }
    }

    @Test fun pauseStopsNotificationsAndPlayResumesFromTheSamePlace() {
        val file=recording(4)
        val player=loaded(file);val handler=player.audio
        try {
            val lastPosition=AtomicReference(0.0)
            ui { handler.output=output { lastPosition.set(it) };handler.play() }
            waitUntil(5000) { lastPosition.get()>=400 }
            assertTrue("The clock must advance",lastPosition.get()>=400)
            val paused=ui { handler.pause();handler.currentPositionMs!! }
            SystemClock.sleep(120)
            val reported=lastPosition.get();SystemClock.sleep(200)
            assertEquals("Pause must stop periodic clock notifications",reported,lastPosition.get(),0.0)
            assertEquals("A paused clock holds still",paused,ui { handler.currentPositionMs!! },20.0)
            ui { handler.restorePausedPosition(paused) }
            waitUntil(2000) { abs(lastPosition.get()-paused)<1.0 }
            assertEquals(paused,lastPosition.get(),1.0)
            ui { handler.play() }
            waitUntil(5000) { lastPosition.get()>=paused+200 }
            assertTrue(lastPosition.get()>=paused+200)
            assertNull(player.error.get())
        } finally { ui { handler.release() };RecordingPcm.delete(file) }
    }

    @Test fun positionsAreReportedInScoreMediaTimeAndSeeksSettle() {
        val file=recording(3)
        val player=loaded(file,offsetMs=500);val handler=player.audio
        try {
            val lastPosition=AtomicReference(-1.0);val settled=AtomicBoolean(false)
            ui {
                handler.output=output { lastPosition.set(it) }
                handler.onSeekSettled={ settled.set(true) }
                handler.seekTo(1000.0)
            }
            waitUntil(3000) { settled.get() }
            assertTrue(settled.get())
            assertEquals(1000.0,lastPosition.get(),1.0)
            assertEquals(1500.0,ui { handler.currentPositionMs!! },1.0)
            ui { handler.applyRecordingOffset(200) }
            assertEquals(1300.0,lastPosition.get(),1.0)
        } finally { ui { handler.release() };RecordingPcm.delete(file) }
    }

    @Test fun changingSpeedWhilePausedKeepsThePositionAndAppliesTheRateWhenPlaying() {
        val file=recording(8)
        val player=loaded(file);val handler=player.audio
        try {
            ui { handler.seekTo(1000.0) }
            SystemClock.sleep(200)
            repeat(80) { i ->
                ui {
                    handler.playbackRate=listOf(.5,1.25,.75,1.0)[i%4]
                    assertEquals("Changing speed must preserve the position",1000.0,handler.currentPositionMs!!,1.0)
                }
            }
            SystemClock.sleep(200)
            assertEquals(1000.0,ui { handler.currentPositionMs!! },1.0)
            ui { handler.playbackRate=1.5;handler.play() }
            waitUntil(5000) { ui { handler.currentPositionMs!! }>=1500 }
            val from=ui { handler.currentPositionMs!! };val started=SystemClock.elapsedRealtime()
            SystemClock.sleep(1500)
            val rate=(ui { handler.currentPositionMs!! }-from)/(SystemClock.elapsedRealtime()-started)
            assertEquals("The new speed must drive the clock",1.5,rate,0.15)
            ui { handler.pause() }
            assertNull(player.error.get())
        } finally { ui { handler.release() };RecordingPcm.delete(file) }
    }
}
