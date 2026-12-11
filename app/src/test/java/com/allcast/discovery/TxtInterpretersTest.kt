package com.allcast.discovery

import com.allcast.model.Capability
import com.allcast.model.DeviceKind
import com.allcast.model.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TxtInterpretersTest {
    private fun service(type: DnsName, instance: String, port: Int, vararg txt: String, address: String = "192.168.1.31") =
        MdnsService(type.child(instance), type, DnsName.of("host.local"), port, TxtRecord.of(*txt), listOf(address))

    // Google Cast.

    @Test fun castReceiver() {
        val c = CastTxt.parse(
            service(Mdns.GoogleCast, "Chromecast-5f1e9c4a", 8009, "id=5F1E9C4A2B7D4E0F8A6B3C2D1E0F9A8B", "fn=Bureau", "md=Chromecast", "ca=201221", "st=0", "ve=05"),
        )!!
        assertEquals("5f1e9c4a2b7d4e0f8a6b3c2d1e0f9a8b", c.id)
        assertFalse(c.isGroup)
        assertTrue(c.videoOut) // 201221 = …0101: bits 0 and 2
        assertTrue(c.audioOut)
        assertEquals(Activity.Idle, c.activity)
        assertEquals(DeviceKind.Dongle, c.kind)
        val s = c.toSighting()!!
        assertEquals("Bureau", s.name)
        assertEquals(Protocol.GoogleCast, s.protocol)
        assertEquals(setOf(Capability.Mirror, Capability.Video, Capability.Photo, Capability.Audio), s.capabilities)
        assertEquals(setOf("192.168.1.31"), s.ipv4)
    }

    @Test fun castBusyFromStOrRs() {
        val busy = CastTxt.parse(service(Mdns.GoogleCast, "a", 8009, "id=1", "st=1", "rs=Casting: Netflix"))!!
        assertEquals(Activity.Busy, busy.activity)
        assertEquals("Casting: Netflix", busy.toSighting()!!.activityText)
        assertEquals(Activity.Busy, CastTxt.parse(service(Mdns.GoogleCast, "a", 8009, "id=1", "rs=YouTube"))!!.activity)
        assertEquals(Activity.Unknown, CastTxt.parse(service(Mdns.GoogleCast, "a", 8009, "id=1"))!!.activity)
        assertEquals(Activity.Idle, CastTxt.parse(service(Mdns.GoogleCast, "a", 8009, "id=1", "st=0", "rs="))!!.activity)
    }

    @Test fun castGroupsAreExcluded() {
        // Port other than 8009 (pychromecast's rule).
        val byPort = CastTxt.parse(service(Mdns.GoogleCast, "Google-Cast-Group-1", 32187, "id=g1", "fn=Toute la maison", "md=Google Cast Group", "ca=2084"))!!
        assertTrue(byPort.isGroup)
        assertNull(byPort.toSighting())
        // Bit 5 alone, or the model alone, on 8009.
        assertTrue(CastTxt.parse(service(Mdns.GoogleCast, "g", 8009, "id=g2", "ca=36"))!!.isGroup)
        assertTrue(CastTxt.parse(service(Mdns.GoogleCast, "g", 8009, "id=g3", "md=Google Cast Group"))!!.isGroup)
    }

    @Test fun castAudioOnlyIsASpeaker() {
        val c = CastTxt.parse(service(Mdns.GoogleCast, "Nest", 8009, "id=n1", "fn=Cuisine", "md=Google Nest Mini", "ca=199172"))!!
        assertFalse(c.videoOut)
        assertEquals(DeviceKind.Speaker, c.kind)
        assertEquals(setOf(Capability.Audio), c.toSighting()!!.capabilities)
    }

    @Test fun castWithoutIdOrOfAnotherTypeIsNotOne() {
        assertNull(CastTxt.parse(service(Mdns.GoogleCast, "x", 8009, "fn=No id")))
        assertNull(CastTxt.parse(service(Mdns.AirPlay, "x", 8009, "id=1")))
    }

    @Test fun castKinds() {
        assertEquals(DeviceKind.Dongle, CastTxt.kind("Chromecast Ultra"))
        assertEquals(DeviceKind.SetTopBox, CastTxt.kind("Freebox Player POP"))
        assertEquals(DeviceKind.SetTopBox, CastTxt.kind("Google TV Streamer"))
        assertEquals(DeviceKind.SetTopBox, CastTxt.kind("SHIELD Android TV"))
        assertEquals(DeviceKind.Tv, CastTxt.kind("BRAVIA 4K VH2"))
        assertEquals(DeviceKind.Tv, CastTxt.kind("Philips Google TV"))
        assertEquals(DeviceKind.Unknown, CastTxt.kind(null))
        assertEquals(DeviceKind.Speaker, CastTxt.kind("Chromecast", videoOut = false))
    }

    // AirPlay.

    @Test fun featuresAreTwoWordsNotConcatenated() {
        assertEquals(0x0000000E5A7FFFF7L, AirPlayTxt.parseFeatures("0x5A7FFFF7,0xE"))
        // LG: lower word not zero-padded.
        assertEquals((0xB8BCF46L shl 32) or 0x7F8AD0L, AirPlayTxt.parseFeatures("0x7F8AD0,0xB8BCF46"))
        assertEquals(0x4A7FDFD5L, AirPlayTxt.parseFeatures("0x4A7FDFD5"))
        assertNull(AirPlayTxt.parseFeatures("0x1,0x2,0x3"))
        assertNull(AirPlayTxt.parseFeatures("zz"))
        assertNull(AirPlayTxt.parseFeatures(""))
        assertEquals(0x244L, AirPlayTxt.parseHex("0x244"))
        assertEquals(0x244L, AirPlayTxt.parseHex("244"))
    }

    @Test fun appleTv3() {
        val a = AirPlayTxt.parse(
            service(Mdns.AirPlay, "Apple TV Chambre", 7000, "deviceid=58:55:CA:1A:2B:3C", "features=0x5A7FFFF7,0xE", "flags=0x244", "model=AppleTV3,2", "srcvers=220.68"),
        )!!
        assertTrue(a.video); assertTrue(a.photo); assertTrue(a.hls); assertTrue(a.screen); assertTrue(a.audio)
        assertTrue(a.needsPin) // 0x200 one-time pairing
        assertFalse(a.sessionActive)
        assertEquals(DeviceKind.SetTopBox, a.kind)
        val s = a.toSighting()
        assertEquals(setOf("58:55:CA:1A:2B:3C"), s.macs)
        assertTrue(s.needsPin)
        assertEquals(setOf(Capability.Video, Capability.MirrorDelayed, Capability.Photo, Capability.Audio), s.capabilities)
        assertEquals(Activity.Unknown, s.activity)
    }

    @Test fun lgTvPlayQueueVideo() {
        val a = AirPlayTxt.parse(service(Mdns.AirPlay, "[LG] webOS TV OLED55C1", 7000, "deviceid=a8:23:fe:11:22:33", "features=0x7F8AD0,0xB8BCF46", "flags=0x4", "manufacturer=LG Electronics", "model=OLED55C1PUB"))!!
        assertFalse(a.feature0()); assertTrue(a.video) // bit 49
        assertFalse(a.photo)
        assertTrue(a.hls)
        assertFalse(a.needsPin)
        assertEquals(DeviceKind.Tv, a.kind)
        // Bit 7 with CoreUtils pairing and no FairPlay: the live screen.
        assertTrue(a.liveScreen)
        assertEquals(setOf(Capability.Video, Capability.MirrorDelayed, Capability.Mirror, Capability.Audio), a.capabilitySet())
    }

    private fun AirPlayInfo.feature0() = features!! and 1L != 0L

    @Test fun sessionActiveIsBit17() {
        val busy = AirPlayTxt.parse(service(Mdns.AirPlay, "Philips", 7000, "deviceid=00:11:22:33:44:55", "flags=0x20044", "features=0x7F8AD0,0xB8BCF46"))!!
        assertTrue(busy.sessionActive)
        assertEquals(Activity.Busy, busy.toSighting().activity)
    }

    @Test fun pinAndPasswordFlags() {
        assertTrue(AirPlayTxt.parse(service(Mdns.AirPlay, "x", 7000, "flags=0x8"))!!.needsPin)
        val pw = AirPlayTxt.parse(service(Mdns.AirPlay, "x", 7000, "flags=0x80"))!!
        assertFalse(pw.needsPin)
        assertTrue(pw.passwordRequired)
        assertTrue(AirPlayTxt.parse(service(Mdns.Raop, "AABBCCDDEEFF@x", 7000, "pw=true"))!!.passwordRequired)
        assertTrue(AirPlayTxt.parse(service(Mdns.AirPlay, "x", 7000, "acl=1"))!!.homeOnly)
    }

    @Test fun raopNameCarriesTheMac() {
        val r = AirPlayTxt.parse(service(Mdns.Raop, "BC455BAE0A4C@[TV] Samsung QN90CA 50", 7000, "am=QN50QN90CA", "ft=0x7F8AD0,0xB8BCF46", "sf=0x20004", "flags=0x4"))!!
        assertTrue(r.raop)
        assertEquals("BC:45:5B:AE:0A:4C", r.deviceId)
        assertEquals("[TV] Samsung QN90CA 50", r.name)
        assertEquals(0x20004L, r.flags) // sf before flags
        val s = r.toSighting()
        assertEquals("Samsung QN90CA 50", s.name)
        assertEquals(Source.Raop, s.source)
        assertEquals(Activity.Busy, s.activity)
    }

    @Test fun tvos18WithoutDeviceId() {
        val a = AirPlayTxt.parse(service(Mdns.AirPlay, "Salon", 7000, "features=0x4A7FDFD5,0x3C155FDE", "model=AppleTV14,1", "pi=2e388006-13ba-4041-9a67-25dd4a43d536"))!!
        assertNull(a.deviceId)
        assertTrue(a.toSighting().macs.isEmpty())
    }

    @Test fun macsNormalise() {
        assertEquals("BC:45:5B:AE:0A:4C", Macs.normalize("bc:45:5b:ae:0a:4c"))
        assertEquals("BC:45:5B:AE:0A:4C", Macs.normalize("BC-45-5B-AE-0A-4C"))
        assertEquals("BC:45:5B:AE:0A:4C", Macs.normalize("bc455bae0a4c"))
        assertNull(Macs.normalize("00:00:00:00:00:00"))
        assertNull(Macs.normalize("bc:45:5b"))
        assertNull(Macs.normalize("not a mac at all"))
        assertEquals("BE:45:5B:AE:0A:4C", Macs.toggleLocal("BC:45:5B:AE:0A:4C"))
        assertTrue(Macs.sameOrLocal("BE:45:5B:AE:0A:4C", "BC:45:5B:AE:0A:4C"))
        assertTrue(Macs.nearby("BE:45:5B:AE:0A:4D", "BC:45:5B:AE:0A:4C"))
        assertFalse(Macs.nearby("BE:45:5B:AE:0A:50", "BC:45:5B:AE:0A:4C"))
        assertFalse(Macs.nearby("BE:45:5B:AF:0A:4D", "BC:45:5B:AE:0A:4C"))
    }

    @Test fun namesForDisplayAndComparison() {
        assertEquals("Samsung QN90CA 50", Names.display("[TV] Samsung QN90CA 50"))
        assertNull(Names.display(" [TV] "))
        assertEquals("televisiondusalon", Names.normalize("[TV] Télévision du Salon"))
        assertEquals(Names.normalize("TV-Salon"), Names.normalize("tv salon"))
    }
}
