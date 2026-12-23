package dev.redstar.phoneasaudio

import android.media.AudioDeviceInfo
import org.junit.Assert.*
import org.junit.Test

class BridgeStateTest {
    @Test fun routeSelectionMatchesHelper() {
        val state = BridgeState()
        assertEquals("duplex", state.mode)
        assertEquals("mic", state.copy(speaker = false).mode)
        assertEquals("speaker", state.copy(microphone = false).mode)
        assertFalse(state.copy(speaker = false, microphone = false).canStart)
    }

    @Test fun mediaOutputChangesDoNotChangeUsbModeQualityOrMic() {
        val active = BridgeState(phase = Phase.CONNECTED, micLive = true, quality = AudioQuality(192_000, 32))
        assertEquals("有线耳机", PhoneAudio.outputLabel(AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertEquals("蓝牙音频", PhoneAudio.outputLabel(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertEquals("蓝牙耳机", PhoneAudio.outputLabel(AudioDeviceInfo.TYPE_BLE_HEADSET))
        assertEquals("手机扬声器", PhoneAudio.outputLabel(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        val switched = active.withOutputDevice("手机扬声器").withOutputDevice("蓝牙音频")
        assertEquals(active.copy(outputDevice = "蓝牙音频"), switched)
        assertEquals("duplex", switched.mode)
        for (next in listOf(switched.onEvent("WAIT"), switched.onEvent("SLEEP"), switched.onEvent("UNPLUGGED"),
            switched.finished(null), active.copy(speaker = false))) {
            assertNull(next.outputDevice)
            assertNull(next.withOutputDevice("有线耳机").outputDevice)
        }
    }

    @Test fun onlyAllowMicOnActiveUnmutedRoute() {
        val start = BridgeState(phase = Phase.AUTHORIZING).onEvent("ROOT")
        val wait = start.onEvent("WAIT")
        assertFalse(wait.mayRecord)
        val connected = wait.onEvent("UP")
        assertTrue(connected.mayRecord)
        assertFalse(connected.copy(muted = true).mayRecord)
        assertFalse(connected.copy(microphone = false).mayRecord)
        assertFalse(connected.onEvent("SLEEP").mayRecord)
        assertFalse(connected.onEvent("UNPLUGGED").mayRecord)
        assertFalse(connected.finished(null).mayRecord)
    }

    @Test fun lateUsbEventsCannotCancelStop() {
        val stopped = BridgeState(phase = Phase.STOPPING)
        for (event in listOf("ROOT", "WAIT", "UP", "SLEEP")) assertEquals(stopped, stopped.onEvent(event))
    }

    @Test fun requireRecoveryAfterUncertainExit() {
        val pending = BridgeState(phase = Phase.CHECKING).onEvent("PENDING").finished(null)
        assertFalse(pending.canStart)
        assertFalse(pending.copy(phase = Phase.RESTORING).finished("ROOT").canStart)
        for (failure in listOf("PENDING", "RESTORE", "UNCERTAIN")) {
            val state = BridgeState(phase = Phase.CONNECTED, micLive = true).finished(failure)
            assertEquals(Check.RECOVERY, state.check)
            assertFalse(state.canStart)
            assertFalse(state.micLive)
            assertTrue(state.copy(phase = Phase.RESTORING).finished(null).canStart)
        }
    }
}
