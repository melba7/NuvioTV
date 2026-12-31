package com.nuvio.tv.core.links

import java.io.StringReader
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

/** A site that is set up on the search server. */
data class SearchSite(val id: String, val name: String)

/** Reads what Jackett answers (Torznab). An answer that is something else ends in a [SearchServerException]. */
internal object JackettAnswers {
    /** The sites that have films or episodes. */
    fun sites(xml: String): List<SearchSite> {
        val sites = mutableListOf<SearchSite>()
        read(xml, "indexers", object : Elements() {
            var id = ""
            var name = ""
            val categories = mutableListOf<Int>()

            override fun start(name: String, attributes: Attributes) {
                when (name) {
                    "indexer" -> { id = attributes.getValue("id").orEmpty(); this.name = ""; categories.clear() }
                    "category" -> attributes.getValue("id")?.toIntOrNull()?.let(categories::add)
                }
            }

            override fun end(name: String, text: String) {
                when (name) {
                    // The descriptions of a site hold no other title.
                    "title" -> if (this.name.isEmpty()) this.name = text
                    "indexer" -> if (id.isNotEmpty() && isVideo(categories)) sites += SearchSite(id, this.name.ifEmpty { id })
                }
            }
        })
        return sites
    }

    fun links(xml: String, site: SearchSite): List<FoundLink> {
        val links = mutableListOf<FoundLink>()
        read(xml, "rss", object : Elements() {
            var isInItem = false
            val texts = HashMap<String, String>()
            val attributes = HashMap<String, String>()
            val categories = mutableListOf<Int>()

            override fun start(name: String, attributes: Attributes) {
                when {
                    name == "item" -> { isInItem = true; texts.clear(); this.attributes.clear(); categories.clear() }
                    !isInItem -> Unit
                    name == "attr" -> attributes.getValue("name")?.let { this.attributes[it.lowercase()] = attributes.getValue("value").orEmpty() }
                    name == "enclosure" -> texts["enclosure"] = attributes.getValue("url").orEmpty()
                }
            }

            override fun end(name: String, text: String) {
                if (!isInItem) return
                when (name) {
                    "category" -> text.toIntOrNull()?.let(categories::add)
                    "item" -> { isInItem = false; link()?.let(links::add) }
                    else -> if (text.isNotEmpty()) texts[name] = text
                }
            }

            private fun link(): FoundLink? {
                val title = texts["title"]?.takeIf { isVideo(categories) } ?: return null
                val places = listOfNotNull(attributes["magneturl"], texts["link"], texts["enclosure"], texts["guid"])
                val torrent = places.firstNotNullOfOrNull(Torrent::ofMagnet) ?: Torrent.ofHash(attributes["infohash"])
                val fileUrl = listOfNotNull(texts["link"], texts["enclosure"]).firstOrNull { it.startsWith("http", ignoreCase = true) }
                if (torrent == null && fileUrl == null) return null
                return FoundLink(
                    title = title, site = site.name, sizeBytes = (texts["size"]?.toLongOrNull() ?: 0).coerceAtLeast(0),
                    seeds = attributes["seeders"]?.toIntOrNull()?.coerceAtLeast(0), publishedAtMs = timeOf(texts["pubDate"]),
                    torrent = torrent, fileUrl = fileUrl,
                )
            }
        })
        return links
    }

    /**
     * Films (2000), episodes (5000) and what a site did not file (8000), not games, music, programs, books and the like. The numbers
     * from 100000 on are the site's own.
     */
    private fun isVideo(categories: List<Int>): Boolean =
        categories.filter { it < 100_000 }.let { known -> known.isEmpty() || known.any { it / 1000 in VIDEO } }

    private fun timeOf(date: String?): Long = try {
        date?.let { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() } ?: 0
    } catch (_: DateTimeParseException) {
        0
    }

    private fun read(xml: String, root: String, elements: Elements) {
        if (xml.contains("<!DOCTYPE", ignoreCase = true)) throw SearchServerException(SearchServerException.Kind.OTHER_ANSWER)
        elements.root = root
        try {
            SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().parse(InputSource(StringReader(xml)), elements)
        } catch (e: SAXException) {
            throw e.exception as? SearchServerException ?: SearchServerException(SearchServerException.Kind.OTHER_ANSWER)
        }
    }

    private abstract class Elements : DefaultHandler() {
        var root = ""
        private var depth = 0
        private val text = StringBuilder()

        abstract fun start(name: String, attributes: Attributes)
        abstract fun end(name: String, text: String)

        final override fun startElement(uri: String?, localName: String, qName: String, attributes: Attributes) {
            val name = localName.ifEmpty { qName.substringAfter(':') }
            if (depth++ == 0 && name != root) {
                // 100 to 102 are Torznab's numbers for a key that is wrong or may not do this.
                val isKeyWrong = name == "error" && attributes.getValue("code") in setOf("100", "101", "102")
                throw SAXException(SearchServerException(if (isKeyWrong) SearchServerException.Kind.WRONG_KEY else SearchServerException.Kind.OTHER_ANSWER))
            }
            text.clear()
            start(name, attributes)
        }

        final override fun characters(ch: CharArray, start: Int, length: Int) {
            text.append(ch, start, length)
        }

        final override fun endElement(uri: String?, localName: String, qName: String) {
            depth--
            end(localName.ifEmpty { qName.substringAfter(':') }, text.toString().trim())
            text.clear()
        }
    }

    private val VIDEO = setOf(2, 5, 8)
}
