package com.sycamorecreek.sonoswidget.sonos.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SonosXmlParserTest {

    @Test
    fun `extractTags parses SOAP envelope in one streaming pass`() {
        val soap = """
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
              <s:Body>
                <u:GetPositionInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
                  <Track>3</Track>
                  <TrackDuration>0:03:45</TrackDuration>
                  <TrackMetaData>&lt;DIDL-Lite&gt;&lt;item&gt;&lt;dc:title&gt;Test&lt;/dc:title&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;</TrackMetaData>
                  <RelTime>0:01:12</RelTime>
                </u:GetPositionInfoResponse>
              </s:Body>
            </s:Envelope>
        """.trimIndent()

        val tags = SonosXmlParser.extractTags(
            soap,
            setOf("Track", "TrackDuration", "TrackMetaData", "RelTime")
        )
        assertEquals("3", tags["Track"])
        assertEquals("0:03:45", tags["TrackDuration"])
        assertEquals("0:01:12", tags["RelTime"])
        assertTrue(tags["TrackMetaData"]?.startsWith("<DIDL-Lite>") == true)
    }

    @Test
    fun `parseDidlLite decodes named, numeric, and double-encoded album art entities`() {
        val didl = """
            <DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">
              <item id="-1" parentID="-1" restricted="true">
                <res duration="0:04:12">x-sonos-spotify:track</res>
                <dc:title>Don&#39;t Stop Me Now &amp; Encore &#x27;26</dc:title>
                <dc:creator>Queen &amp; Friends</dc:creator>
                <upnp:album>Jazz</upnp:album>
                <upnp:albumArtURI>/getaa?s=1&amp;amp;u=x-sonos-spotify%3Atrack%3A123</upnp:albumArtURI>
              </item>
            </DIDL-Lite>
        """.trimIndent()

        val meta = SonosXmlParser.parseDidlLite(didl)
        assertNotNull(meta)
        meta!!
        assertEquals("Don't Stop Me Now & Encore '26", meta.title)
        assertEquals("Queen & Friends", meta.artist)
        assertEquals("Jazz", meta.album)
        assertEquals("/getaa?s=1&u=x-sonos-spotify%3Atrack%3A123", meta.albumArtUri)
        assertEquals("0:04:12", meta.durationText)
    }

    @Test
    fun `parseDidlLite falls back cleanly on malformed radio stream XML`() {
        val malformed = """
            <DIDL-Lite><item><res duration="0:00:00">aac://stream</res>
            <dc:title>Rock & Roll Radio &#39;99</dc:title>
            <dc:creator>FM Host</dc:creator>
            </item></DIDL-Lite>
        """.trimIndent()

        val meta = SonosXmlParser.parseDidlLite(malformed)
        assertNotNull(meta)
        meta!!
        assertEquals("Rock & Roll Radio '99", meta.title)
        assertEquals("FM Host", meta.artist)
        assertEquals("0:00:00", meta.durationText)
    }

    @Test
    fun `parseZoneGroupState handles surround satellites, invisible speakers, and XML-escaped zone names`() {
        val zoneGroupXml = """
            <ZoneGroupState>
              <ZoneGroups>
                <ZoneGroup Coordinator="RINCON_LIVING" ID="RINCON_LIVING:1">
                  <ZoneGroupMember UUID="RINCON_LIVING" Location="http://192.168.1.10:1400/xml/device_description.xml" ZoneName="Living &amp; Dining">
                    <Satellite UUID="RINCON_SURROUND_L" Location="http://192.168.1.11:1400/xml/device_description.xml" ZoneName="Living &amp; Dining" />
                  </ZoneGroupMember>
                  <ZoneGroupMember UUID="RINCON_SUB" Location="http://192.168.1.12:1400/xml/device_description.xml" ZoneName="Living Sub" Invisible="1" />
                  <ZoneGroupMember UUID="RINCON_KITCHEN" Location="http://192.168.1.20:1400/xml/device_description.xml" ZoneName="Owen&apos;s Kitchen" />
                </ZoneGroup>
                <ZoneGroup Coordinator="RINCON_OFFICE" ID="RINCON_OFFICE:2">
                  <ZoneGroupMember UUID="RINCON_OFFICE" Location="http://192.168.1.30:1400/xml/device_description.xml" ZoneName="Office" />
                </ZoneGroup>
              </ZoneGroups>
            </ZoneGroupState>
        """.trimIndent()

        val groups = SonosXmlParser.parseZoneGroupState(zoneGroupXml)
        assertEquals(2, groups.size)

        val living = groups[0]
        assertEquals("RINCON_LIVING", living.coordinatorId)
        assertEquals(2, living.members.size) // Invisible sub excluded; satellite nested inside member does not break parse
        assertEquals("Living & Dining", living.members[0].zoneName)
        assertEquals("192.168.1.10", living.members[0].ip)
        assertTrue(living.members[0].isCoordinator)
        assertEquals("Owen's Kitchen", living.members[1].zoneName)
        assertEquals("192.168.1.20", living.members[1].ip)

        val office = groups[1]
        assertEquals("RINCON_OFFICE", office.coordinatorId)
        assertEquals("Office", office.members.single().zoneName)
    }

    @Test
    fun `parseQueueDidl extracts ordered queue tracks with 1-based positions`() {
        val didl = """
            <DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">
              <item id="Q:0/1"><dc:title>First Song</dc:title><dc:creator>Artist A</dc:creator><upnp:album>Album A</upnp:album></item>
              <item id="Q:0/2"><dc:title>Second &#39;Song&#39;</dc:title><upnp:artist>Artist B</upnp:artist><upnp:albumArtURI>/getaa?s=1&amp;amp;u=abc</upnp:albumArtURI></item>
            </DIDL-Lite>
        """.trimIndent()

        val queue = SonosXmlParser.parseQueueDidl(didl, startIndex = 4)
        assertEquals(2, queue.size)
        assertEquals(5, queue[0].position)
        assertEquals("First Song", queue[0].title)
        assertEquals("Artist A", queue[0].artist)
        assertEquals(6, queue[1].position)
        assertEquals("Second 'Song'", queue[1].title)
        assertEquals("Artist B", queue[1].artist)
        assertEquals("/getaa?s=1&u=abc", queue[1].albumArtUri)
    }

    @Test
    fun `parseFavoritesDidl parses embedded resMD and builds fallback DIDL when resMD is absent`() {
        val didl = """
            <DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns:r="urn:schemas-rinconnetworks-com:metadata-1-0/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">
              <item id="FV:2/1">
                <dc:title>Chill Mix</dc:title>
                <res>x-rincon-cpcontainer:1006206cplaylist</res>
                <upnp:albumArtURI>https://img.example/chill.jpg</upnp:albumArtURI>
                <r:resMD>&lt;DIDL-Lite&gt;&lt;item id="1"&gt;&lt;dc:title&gt;Chill Mix&lt;/dc:title&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;</r:resMD>
              </item>
              <item id="FV:2/2">
                <dc:title>Jazz &amp; Blues</dc:title>
                <res>x-sonosapi-stream:s123?sid=254&amp;flags=8224</res>
              </item>
            </DIDL-Lite>
        """.trimIndent()

        val favorites = SonosXmlParser.parseFavoritesDidl(didl)
        assertEquals(2, favorites.size)
        assertEquals("FV:2/1", favorites[0].id)
        assertEquals("Chill Mix", favorites[0].title)
        assertEquals("<DIDL-Lite><item id=\"1\"><dc:title>Chill Mix</dc:title></item></DIDL-Lite>", favorites[0].metadata)

        assertEquals("FV:2/2", favorites[1].id)
        assertEquals("Jazz & Blues", favorites[1].title)
        assertEquals("x-sonosapi-stream:s123?sid=254&flags=8224", favorites[1].uri)
        assertTrue(favorites[1].metadata.contains("Jazz &amp; Blues"))
        assertNull(favorites[1].albumArtUri)
    }
}
