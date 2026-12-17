package com.allcast.discovery

import com.allcast.model.DeviceKind
import com.allcast.model.Protocol
import com.allcast.model.TvPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvPlatformsTest {
    /** A Roku's ECP device-info (fields as Roku's ECP documentation lists them; values made up). */
    private val rokuInfo = """<?xml version="1.0" encoding="UTF-8" ?>
<device-info>
  <udn>29380000-0000-1000-8000-b0a737000061</udn>
  <serial-number>X00400000061</serial-number>
  <vendor-name>Roku</vendor-name>
  <model-name>Roku Express 4K</model-name>
  <model-number>3940X</model-number>
  <is-tv>false</is-tv>
  <is-stick>false</is-stick>
  <wifi-mac>b0:a7:37:00:00:61</wifi-mac>
  <network-type>wifi</network-type>
  <user-device-name>Roku Chambre</user-device-name>
  <friendly-device-name>Roku Chambre Express 4K</friendly-device-name>
  <friendly-model-name>Roku Express 4K</friendly-model-name>
  <power-mode>PowerOn</power-mode>
</device-info>"""

    private val lgDescription = """<?xml version="1.0"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <device>
    <deviceType>urn:schemas-upnp-org:device:Basic:1</deviceType>
    <friendlyName>[LG] webOS TV UK6300</friendlyName>
    <manufacturer>LG Electronics</manufacturer>
    <modelName>43UK6300MLB</modelName>
  </device>
</root>"""

    private val panasonicDescription = """<?xml version="1.0"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <device>
    <deviceType>urn:panasonic-com:device:p00RemoteController:1</deviceType>
    <friendlyName>VIERA TX-50EX700</friendlyName>
    <manufacturer>Panasonic</manufacturer>
    <modelName>VIERA</modelName>
  </device>
</root>"""

    @Test fun rokuDeviceInfo() {
        val i = TvPlatforms.roku(rokuInfo)!!
        assertEquals("Roku Chambre", i.name)
        assertEquals("Roku Express 4K", i.model)
        assertEquals("Roku", i.manufacturer)
        assertEquals(setOf("B0:A7:37:00:00:61"), i.macs)
        assertEquals(DeviceKind.SetTopBox, i.kind)
        assertEquals(Power.On, i.power)
        val tv = TvPlatforms.roku(rokuInfo.replace("<is-tv>false", "<is-tv>true").replace("PowerOn", "DisplayOff"))!!
        assertEquals(DeviceKind.Tv, tv.kind)
        assertEquals(Power.Standby, tv.power)
    }

    @Test fun lgAndPanasonicDescriptions() {
        val lg = TvPlatforms.parse(Ssdp.Target.WebOs, lgDescription)!!
        assertEquals("webOS TV UK6300", lg.name)
        assertEquals("43UK6300MLB", lg.model)
        assertEquals(DeviceKind.Tv, lg.kind)
        val pana = TvPlatforms.parse(Ssdp.Target.Panasonic, panasonicDescription)!!
        assertEquals("VIERA TX-50EX700", pana.name)
        assertEquals("Panasonic", pana.manufacturer)
    }

    @Test fun anotherMakersDescriptionIsRefused() {
        assertNull(TvPlatforms.parse(Ssdp.Target.WebOs, panasonicDescription))
        assertNull(TvPlatforms.parse(Ssdp.Target.Panasonic, lgDescription))
    }

    @Test fun malformedInputIsNull() {
        assertNull(TvPlatforms.roku("not xml"))
        assertNull(TvPlatforms.roku(lgDescription))
        assertNull(TvPlatforms.upnp(rokuInfo, Ssdp.Target.WebOs))
        assertNull(TvPlatforms.upnp("<root></root>", Ssdp.Target.WebOs))
        assertNull(TvPlatforms.roku("<device-info>" + "x".repeat(TvPlatforms.MAX_BODY) + "</device-info>"))
        // The DOCTYPE is skipped whole: no entity is ever expanded.
        val xxe = """<!DOCTYPE d [<!ENTITY e SYSTEM "file:///etc/passwd">]><device-info><user-device-name>&e;</user-device-name></device-info>"""
        assertEquals("&e;", TvPlatforms.roku(xxe)!!.name)
    }

    private fun fireService(instance: String, vararg txt: String, ip: String = "192.168.1.60") =
        MdnsService(Mdns.FireTv.child(instance), Mdns.FireTv, DnsName.of("h.local"), 4070, TxtRecord.of(*txt), listOf(ip))

    @Test fun fireTvFromItsMdnsRecord() {
        val x = TvPlatforms.fireTv(fireService("amzn.dmgr:9A1B2C3D4E5F:abc:1", "n=Fire TV Stick 4K", "t=AFTMM")).sighting!!
        assertEquals(Source.FireTv, x.source)
        assertEquals(Protocol.Miracast, x.protocol)
        assertEquals("192.168.1.60", x.host)
        assertEquals("Fire TV Stick 4K", x.name)
        assertEquals(TvPlatform.FireTv, x.platform)
        assertTrue(x.capabilities.isEmpty())
        // A model code alone is enough; an identifier instance name is never shown as the name.
        val byCode = TvPlatforms.fireTv(fireService("amzn.dmgr:9A1B2C3D4E5F:abc:1", "t=AFTKA")).sighting!!
        assertNull(byCode.name)
        assertEquals("Fire TV", byCode.model)
    }

    @Test fun otherAmazonDevicesAreLeftOut() {
        val tablet = TvPlatforms.fireTv(fireService("amzn.dmgr:77", "n=Pierre's Fire", "t=KFTRWI"))
        assertNull(tablet.sighting)
        assertTrue(tablet.why, "no Fire TV" in tablet.why)
        assertNull(TvPlatforms.fireTv(MdnsService(Mdns.FireTv.child("Fire TV"), Mdns.FireTv, DnsName.of("h.local"), 1, TxtRecord.Empty, listOf("fe80::1"))).sighting)
    }

    @Test fun ssdpSightingWithoutDescriptionKeepsTheFamilyName() {
        val r = Ssdp.Reply(Ssdp.Target.WebOs, "192.168.1.70", "http://192.168.1.70:1844/d.xml")
        val x = TvPlatforms.sighting(r, null)
        assertEquals(Source.WebOs, x.source)
        assertNull(x.name)
        assertEquals("LG webOS TV", x.model)
        assertEquals(DeviceKind.Tv, x.kind)
        assertTrue(x.capabilities.isEmpty())
    }
}
