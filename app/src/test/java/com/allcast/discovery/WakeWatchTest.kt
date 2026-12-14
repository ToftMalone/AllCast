package com.allcast.discovery

import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.DeviceState
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import com.allcast.model.WakeSource
import com.allcast.model.WakeTarget
import org.junit.Assert.assertEquals
import org.junit.Test

class WakeWatchTest {
    private val target = WakeTarget("BC:45:5B:AE:0A:4C", "192.168.1.93", WakeSource.Samsung)
    private val start = 1_000L

    private fun tv(id: String = "mac:BC:45:5B:AE:0A:4C", state: DeviceState, host: String = "192.168.1.93", wake: WakeTarget? = null) =
        Device(id, "Samsung", DeviceKind.Tv, listOf(Endpoint(Protocol.AirPlay, host, 7000, setOf(Capability.Mirror))), state, wake = wake)

    private val watch = WakeWatch(target, "mac:BC:45:5B:AE:0A:4C", start)

    @Test fun wokeOnIdleOrBusy() {
        assertEquals(WakeState.Woke, watch.update(listOf(tv(state = DeviceState.Idle)), start + 5_000))
        assertEquals(WakeState.Woke, watch.update(listOf(tv(state = DeviceState.Busy)), start + 5_000))
    }

    @Test fun waitsOnStandbyUnknownOrGone() {
        assertEquals(WakeState.Waiting, watch.update(listOf(tv(state = DeviceState.Standby)), start + 5_000))
        assertEquals(WakeState.Waiting, watch.update(listOf(tv(state = DeviceState.Unknown)), start + 5_000))
        assertEquals(WakeState.Waiting, watch.update(emptyList(), start + 5_000))
    }

    @Test fun foundByItsMacOrAddressAfterAnIdChange() {
        assertEquals(WakeState.Woke, watch.update(listOf(tv(id = "cast:abc", state = DeviceState.Idle, host = "192.168.1.94", wake = target)), start + 5_000))
        assertEquals(WakeState.Woke, watch.update(listOf(tv(id = "ip:192.168.1.93", state = DeviceState.Idle)), start + 5_000))
        // Another TV waking does not count.
        assertEquals(WakeState.Waiting, watch.update(listOf(tv(id = "other", state = DeviceState.Idle, host = "192.168.1.20")), start + 5_000))
    }

    @Test fun noAnswerAtExactlyFortySeconds() {
        val asleep = listOf(tv(state = DeviceState.Standby))
        assertEquals(WakeState.Waiting, watch.update(asleep, start + 39_999))
        assertEquals(WakeState.NoAnswer, watch.update(asleep, start + 40_000))
    }
}
