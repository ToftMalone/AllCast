package com.allcast.ui.home

import com.allcast.R
import com.allcast.model.DeviceKind
import org.junit.Assert.assertEquals
import org.junit.Test

/** The connecting checklist's first step names what the device is (« TV trouvée sur le Wi-Fi »), as the mockup does. */
class FoundStepLabelTest {
    @Test fun namesTheKindWhenKnown() {
        assertEquals(R.string.castflow_step_found_tv, foundStepLabel(DeviceKind.Tv))
        assertEquals(R.string.castflow_step_found_box, foundStepLabel(DeviceKind.SetTopBox))
        assertEquals(R.string.castflow_step_found_speaker, foundStepLabel(DeviceKind.Speaker))
    }

    @Test fun genericOtherwise() {
        listOf(DeviceKind.Dongle, DeviceKind.Computer, DeviceKind.Unknown, null).forEach {
            assertEquals(R.string.castflow_step_found, foundStepLabel(it))
        }
    }
}
