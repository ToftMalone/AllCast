package com.allcast.ui.miracast

import com.allcast.ui.miracast.SystemCast.Entry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SystemCastTest {
    private val picker = Entry("Smart View picker", SystemCast.ACTION_MAIN, SystemCast.SMART_VIEW, SystemCast.SMART_VIEW_PICKER)
    private val activity = Entry("Smart View activity", SystemCast.ACTION_MAIN, SystemCast.SMART_VIEW, SystemCast.SMART_VIEW_ACTIVITY)
    private val wfd = Entry("Samsung WFD picker", SystemCast.ACTION_SAMSUNG_WFD_PICKER)
    private val cast = Entry("Cast settings", SystemCast.ACTION_CAST_SETTINGS)
    private val wireless = Entry("Wireless settings", SystemCast.ACTION_WIRELESS_SETTINGS)

    @Test fun smartViewWithoutLauncherOpensItsPickerFirst() {
        assertEquals(listOf(picker, activity, wfd), SystemCast.candidates(smartView = true))
    }

    @Test fun smartViewLauncherComesAfterThePicker() {
        val launcher = Entry("Smart View launcher", SystemCast.ACTION_MAIN, SystemCast.SMART_VIEW, "${SystemCast.SMART_VIEW}.Main")
        assertEquals(listOf(picker, launcher, activity, wfd), SystemCast.candidates(true, "${SystemCast.SMART_VIEW}.Main"))
    }

    @Test fun aLauncherThatIsThePickerOrTheActivityIsNotTriedTwice() {
        assertEquals(listOf(picker, activity, wfd), SystemCast.candidates(true, SystemCast.SMART_VIEW_PICKER))
        val launcherActivity = activity.copy(name = "Smart View launcher")
        assertEquals(listOf(picker, launcherActivity, wfd), SystemCast.candidates(true, SystemCast.SMART_VIEW_ACTIVITY))
    }

    @Test fun neverGoogleCastSettingsWhileSmartViewIsThere() {
        listOf(null, "${SystemCast.SMART_VIEW}.Main", SystemCast.SMART_VIEW_PICKER).forEach { launcher ->
            val actions = SystemCast.candidates(true, launcher).map { it.action }
            assertFalse(SystemCast.ACTION_CAST_SETTINGS in actions)
            assertFalse(SystemCast.ACTION_WIRELESS_SETTINGS in actions)
        }
    }

    @Test fun withoutSmartViewCastSettingsThenWireless() {
        assertEquals(listOf(cast, wireless), SystemCast.candidates(smartView = false))
        // A launcher class without Smart View enabled changes nothing.
        assertEquals(listOf(cast, wireless), SystemCast.candidates(false, "${SystemCast.SMART_VIEW}.Main"))
    }

    @Test fun journalNamesTheComponentShortOrTheAction() {
        assertEquals("com.samsung.android.smartmirroring/.CastingDialog", picker.describe())
        assertEquals("com.samsung.wfd.LAUNCH_WFD_PICKER_DLG", wfd.describe())
        assertEquals("a.b/c.D", Entry("x", null, "a.b", "c.D").describe())
    }

    @Test fun phoneMiracastNeverTurnsUnknownIntoNone() {
        assertEquals(PhoneMiracast.SmartView, SystemCast.phoneMiracast(smartView = true, wfdConfig = false))
        assertEquals(PhoneMiracast.SmartView, SystemCast.phoneMiracast(smartView = true, wfdConfig = null))
        assertEquals(PhoneMiracast.System, SystemCast.phoneMiracast(smartView = false, wfdConfig = true))
        assertEquals(PhoneMiracast.None, SystemCast.phoneMiracast(smartView = false, wfdConfig = false))
        assertEquals(PhoneMiracast.Unknown, SystemCast.phoneMiracast(smartView = false, wfdConfig = null))
    }
}
