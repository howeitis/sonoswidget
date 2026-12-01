package com.sycamorecreek.sonoswidget.sonos.local

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import java.net.URI
import javax.xml.parsers.SAXParserFactory

/**
 * Pure, JVM-testable XML parser for Sonos UPnP SOAP responses, DIDL-Lite
 * metadata, queue/favorites browse results, and zone group topology.
 *
 * Uses streaming [SAXParserFactory] (part of both the JDK and Android runtime)
 * to avoid per-poll Regex compilation overhead and to decode all standard and
 * numeric XML character entities (such as `&#39;` / `&#x27;` in track titles
 * and `&amp;` / `&apos;` in room names). Falls back to pre-compiled regexes
 * only if a speaker returns malformed XML.
 */
internal object SonosXmlParser {

    private val DECIMAL_ENTITY_REGEX = Regex("&#(\\d+);")
    private val HEX_ENTITY_REGEX = Regex("&#[xX]([0-9a-fA-F]+);")
    private val FALLBACK_DURATION_REGEX = Regex("""duration="([^"]+)"""")

    /** Escapes text for safe embedding inside XML elements or attributes. */
    fun escapeXml(text: String): String = buildString(text.length) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    /**
     * Decodes named and numeric XML entities (`&lt;`, `&gt;`, `&amp;`, `&quot;`,
     * `&apos;`, `&#39;`, `&#x27;`, etc.) in a single pass for numeric entities
     * followed by named entities (decoding `&amp;` last so double-encoded
     * `&amp;lt;` unescapes one level at a time).
     */
    fun decodeXmlEntities(text: String): String {
        if ('&' !in text) return text
        var result = DECIMAL_ENTITY_REGEX.replace(text) { m ->
            val cp = m.groupValues[1].toIntOrNull()
            if (cp != null && Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else m.value
        }
        result = HEX_ENTITY_REGEX.replace(result) { m ->
            val cp = m.groupValues[1].toIntOrNull(16)
            if (cp != null && Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else m.value
        }
        return result
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
    }

    /**
     * Extracts text values for one or more element names from an XML document in
     * a single streaming SAX pass. Keys match either full qName (`dc:title`) or
     * local name (`title`).
     */
    fun extractTags(xml: String, targetTags: Set<String>): Map<String, String> {
        if (xml.isBlank() || targetTags.isEmpty()) return emptyMap()
        val found = HashMap<String, String>(targetTags.size)
        val parsed = parseSax(xml, object : DefaultHandler() {
            private var activeTag: String? = null
            private val buffer = StringBuilder()

            override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
                val match = matchTag(qName, targetTags)
                if (match != null && match !in found) {
                    activeTag = match
                    buffer.setLength(0)
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (activeTag != null) buffer.append(ch, start, length)
            }

            override fun endElement(uri: String?, localName: String?, qName: String) {
                val current = activeTag ?: return
                if (qName == current || qName.substringAfter(':') == current) {
                    found[current] = buffer.toString().trim()
                    activeTag = null
                }
            }
        })
        if (parsed) return found

        // Defensive fallback for malformed XML from third-party radio streams.
        for (tag in targetTags) {
            if (tag !in found) {
                extractTagFallback(xml, tag)?.let { found[tag] = it }
            }
        }
        return found
    }

    fun extractTagValue(xml: String, tagName: String): String? =
        extractTags(xml, setOf(tagName))[tagName]

    /** Parses DIDL-Lite track metadata embedded inside GetPositionInfo / GetMediaInfo. */
    fun parseDidlLite(didl: String): TrackMetadata? {
        if (didl.isBlank() || !didl.contains("DIDL-Lite", ignoreCase = true)) return null

        var title = ""
        var creator = ""
        var artist = ""
        var album = ""
        var albumArtUri: String? = null
        var durationText: String? = null

        val parsed = parseSax(didl, object : DefaultHandler() {
            private var currentTag: String? = null
            private val buf = StringBuilder()

            override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
                val local = qName.substringAfter(':')
                if (local == "res" && durationText == null) {
                    attributes.getValue("duration")?.takeIf { it.isNotBlank() }?.let {
                        durationText = it
                    }
                }
                if (local in DIDL_TRACK_TAGS) {
                    currentTag = qName
                    buf.setLength(0)
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (currentTag != null) buf.append(ch, start, length)
            }

            override fun endElement(uri: String?, localName: String?, qName: String) {
                if (qName != currentTag) return
                val value = decodeXmlEntities(buf.toString().trim())
                when (qName.substringAfter(':')) {
                    "title" -> if (title.isEmpty()) title = value
                    "creator" -> if (creator.isEmpty()) creator = value
                    "artist" -> if (artist.isEmpty()) artist = value
                    "album" -> if (album.isEmpty()) album = value
                    "albumArtURI" -> if (albumArtUri == null && value.isNotEmpty()) albumArtUri = value
                }
                currentTag = null
            }
        })

        if (!parsed) {
            title = extractTagFallback(didl, "dc:title")?.let(::decodeXmlEntities).orEmpty()
            creator = extractTagFallback(didl, "dc:creator")?.let(::decodeXmlEntities).orEmpty()
            artist = extractTagFallback(didl, "upnp:artist")?.let(::decodeXmlEntities).orEmpty()
            album = extractTagFallback(didl, "upnp:album")?.let(::decodeXmlEntities).orEmpty()
            albumArtUri = extractTagFallback(didl, "upnp:albumArtURI")?.let(::decodeXmlEntities)?.ifEmpty { null }
            durationText = FALLBACK_DURATION_REGEX.find(didl)?.groupValues?.get(1)
        }

        return TrackMetadata(
            title = title,
            artist = creator.ifEmpty { artist },
            album = album,
            albumArtUri = albumArtUri,
            durationText = durationText
        )
    }

    /** Parses DIDL-Lite from a ContentDirectory queue browse (Q:0). */
    fun parseQueueDidl(didl: String, startIndex: Int): List<QueueItemInfo> {
        if (didl.isBlank()) return emptyList()
        val items = mutableListOf<QueueItemInfo>()

        val parsed = parseSax(didl, object : DefaultHandler() {
            private var inItem = false
            private var currentTag: String? = null
            private val buf = StringBuilder()
            private var title = ""
            private var creator = ""
            private var artist = ""
            private var album = ""
            private var albumArtUri: String? = null

            override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
                val local = qName.substringAfter(':')
                if (local == "item") {
                    inItem = true
                    title = ""
                    creator = ""
                    artist = ""
                    album = ""
                    albumArtUri = null
                } else if (inItem && local in DIDL_TRACK_TAGS) {
                    currentTag = qName
                    buf.setLength(0)
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (currentTag != null) buf.append(ch, start, length)
            }

            override fun endElement(uri: String?, localName: String?, qName: String) {
                val local = qName.substringAfter(':')
                if (qName == currentTag) {
                    val value = decodeXmlEntities(buf.toString().trim())
                    when (local) {
                        "title" -> if (title.isEmpty()) title = value
                        "creator" -> if (creator.isEmpty()) creator = value
                        "artist" -> if (artist.isEmpty()) artist = value
                        "album" -> if (album.isEmpty()) album = value
                        "albumArtURI" -> if (albumArtUri == null && value.isNotEmpty()) albumArtUri = value
                    }
                    currentTag = null
                } else if (local == "item" && inItem) {
                    items.add(
                        QueueItemInfo(
                            position = startIndex + items.size + 1,
                            title = title.ifEmpty { "Unknown" },
                            artist = creator.ifEmpty { artist },
                            album = album,
                            albumArtUri = albumArtUri
                        )
                    )
                    inItem = false
                }
            }
        })

        return if (parsed) items else emptyList()
    }

    /** Parses DIDL-Lite from a Sonos Favorites browse (FV:2). */
    fun parseFavoritesDidl(didl: String): List<FavoriteInfo> {
        if (didl.isBlank()) return emptyList()
        val favorites = mutableListOf<FavoriteInfo>()

        val parsed = parseSax(didl, object : DefaultHandler() {
            private var inItem = false
            private var currentTag: String? = null
            private val buf = StringBuilder()
            private var id: String? = null
            private var title: String? = null
            private var uri: String? = null
            private var albumArtUri: String? = null
            private var resMd: String? = null

            override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
                val local = qName.substringAfter(':')
                if (local == "item") {
                    inItem = true
                    id = attributes.getValue("id")
                    title = null
                    this.uri = null
                    albumArtUri = null
                    resMd = null
                } else if (inItem && local in FAVORITE_ITEM_TAGS) {
                    currentTag = qName
                    buf.setLength(0)
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (currentTag != null) buf.append(ch, start, length)
            }

            override fun endElement(uri: String?, localName: String?, qName: String) {
                val local = qName.substringAfter(':')
                if (qName == currentTag) {
                    val raw = buf.toString().trim()
                    when (local) {
                        "title" -> if (title == null && raw.isNotEmpty()) title = decodeXmlEntities(raw)
                        "res" -> if (this.uri == null && raw.isNotEmpty()) this.uri = decodeXmlEntities(raw)
                        "albumArtURI" -> if (albumArtUri == null && raw.isNotEmpty()) albumArtUri = decodeXmlEntities(raw)
                        "resMD" -> if (resMd == null && raw.isNotEmpty()) resMd = raw
                    }
                    currentTag = null
                } else if (local == "item" && inItem) {
                    val itemId = id
                    val itemUri = this.uri
                    if (!itemId.isNullOrBlank() && !itemUri.isNullOrBlank()) {
                        val itemTitle = title ?: "Favorite"
                        // SAX already decoded one level of XML entities on <r:resMD> text.
                        val metadata = resMd?.takeIf { it.isNotBlank() }
                            ?: buildFallbackFavoriteMetadata(itemId, itemTitle, itemUri, albumArtUri)
                        favorites.add(
                            FavoriteInfo(
                                id = itemId,
                                title = itemTitle,
                                uri = itemUri,
                                metadata = metadata,
                                albumArtUri = albumArtUri
                            )
                        )
                    }
                    inItem = false
                }
            }
        })

        return if (parsed) favorites else emptyList()
    }

    /**
     * Parses decoded `<ZoneGroupState>` XML into [ZoneGroup] objects.
     * Naturally handles both self-closing `<ZoneGroupMember .../>` and surround
     * sound `<ZoneGroupMember ...><Satellite .../></ZoneGroupMember>` elements,
     * while decoding XML entities inside `ZoneName` attributes.
     */
    fun parseZoneGroupState(xml: String): List<ZoneGroup> {
        if (xml.isBlank()) return emptyList()
        val groups = mutableListOf<ZoneGroup>()

        val parsed = parseSax(xml, object : DefaultHandler() {
            private var currentCoordinatorId: String? = null
            private var currentGroupId: String? = null
            private var currentMembers: MutableList<ZoneGroupMember>? = null

            override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
                when (qName.substringAfter(':')) {
                    "ZoneGroup" -> {
                        val coordinator = attributes.getValue("Coordinator")
                        if (!coordinator.isNullOrBlank()) {
                            currentCoordinatorId = coordinator
                            currentGroupId = attributes.getValue("ID") ?: coordinator
                            currentMembers = mutableListOf()
                        }
                    }
                    "ZoneGroupMember" -> {
                        val members = currentMembers ?: return
                        val coordinator = currentCoordinatorId ?: return
                        val invisible = attributes.getValue("Invisible")
                        if (invisible == "1" || invisible.equals("true", ignoreCase = true)) return
                        val uuid = attributes.getValue("UUID") ?: return
                        val zoneName = attributes.getValue("ZoneName") ?: "Unknown"
                        val location = attributes.getValue("Location") ?: ""
                        val (ip, port) = parseLocationUrl(location)
                        members.add(
                            ZoneGroupMember(
                                uuid = uuid,
                                zoneName = zoneName,
                                ip = ip,
                                port = port,
                                isCoordinator = uuid == coordinator
                            )
                        )
                    }
                }
            }

            override fun endElement(uri: String?, localName: String?, qName: String) {
                if (qName.substringAfter(':') == "ZoneGroup") {
                    val coordinator = currentCoordinatorId
                    val groupId = currentGroupId
                    val members = currentMembers
                    if (coordinator != null && groupId != null && !members.isNullOrEmpty()) {
                        groups.add(
                            ZoneGroup(
                                coordinatorId = coordinator,
                                groupId = groupId,
                                members = members
                            )
                        )
                    }
                    currentCoordinatorId = null
                    currentGroupId = null
                    currentMembers = null
                }
            }
        })

        return if (parsed) groups else emptyList()
    }

    private fun buildFallbackFavoriteMetadata(
        id: String,
        title: String,
        uri: String,
        albumArtUri: String?
    ): String {
        val artTag = if (!albumArtUri.isNullOrBlank()) {
            "<upnp:albumArtURI>${escapeXml(albumArtUri)}</upnp:albumArtURI>"
        } else ""
        return """
            <DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns:r="urn:schemas-rinconnetworks-com:metadata-1-0/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">
                <item id="${escapeXml(id)}" parentID="FV:2" restricted="true">
                    <dc:title>${escapeXml(title)}</dc:title>
                    <upnp:class>object.item.sonos-favorite</upnp:class>
                    <res>${escapeXml(uri)}</res>
                    $artTag
                </item>
            </DIDL-Lite>
        """.trimIndent()
    }

    private fun parseLocationUrl(location: String): Pair<String, Int> {
        return try {
            val uri = URI(location)
            val ip = uri.host ?: "0.0.0.0"
            val port = if (uri.port > 0) uri.port else 1400
            ip to port
        } catch (_: Exception) {
            "0.0.0.0" to 1400
        }
    }

    private fun matchTag(qName: String, targets: Set<String>): String? {
        if (qName in targets) return qName
        val local = qName.substringAfter(':')
        return if (local in targets) local else null
    }

    private fun parseSax(xml: String, handler: DefaultHandler): Boolean {
        return try {
            val factory = SAXParserFactory.newInstance().apply {
                isNamespaceAware = false
                // Guard against XXE/external DTD resolution where supported.
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            }
            val parser = factory.newSAXParser()
            val wrappedHandler = object : DefaultHandler() {
                override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
                    InputSource(StringReader(""))

                override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) =
                    handler.startElement(uri, localName, qName, attributes)

                override fun characters(ch: CharArray, start: Int, length: Int) =
                    handler.characters(ch, start, length)

                override fun endElement(uri: String?, localName: String?, qName: String) =
                    handler.endElement(uri, localName, qName)
            }
            parser.parse(InputSource(StringReader(xml)), wrappedHandler)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun extractTagFallback(xml: String, tagName: String): String? {
        val open = "<$tagName"
        val start = xml.indexOf(open)
        if (start < 0) return null
        val contentStart = xml.indexOf('>', start)
        if (contentStart < 0) return null
        val end = xml.indexOf("</$tagName>", contentStart + 1)
        if (end < 0) return null
        return decodeXmlEntities(xml.substring(contentStart + 1, end).trim())
    }

    private val DIDL_TRACK_TAGS = setOf("title", "creator", "artist", "album", "albumArtURI")
    private val FAVORITE_ITEM_TAGS = setOf("title", "res", "albumArtURI", "resMD")
}
