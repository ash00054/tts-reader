package com.dramareader

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.util.zip.ZipFile

data class Chapter(val title: String, val paragraphs: List<String>, val nextUrl: String? = null)
data class Book(val title: String, val chapters: List<Chapter>)

class TextIngestionRepository(private val http: OkHttpClient = OkHttpClient()) {
    private val blocks = "p, h1, h2, h3, h4, li, blockquote, div"

    suspend fun loadEpub(file: File): Book = withContext(Dispatchers.IO) {
        ZipFile(file).use { zip ->
            fun read(path: String): String? =
                zip.getEntry(path)?.let { e -> zip.getInputStream(e).use { it.readBytes().toString(Charsets.UTF_8) } }
            fun xml(path: String): Document =
                Jsoup.parse(read(path) ?: throw IOException("Missing $path"), "", Parser.xmlParser())

            val opfPath = xml("META-INF/container.xml").selectFirst("rootfile")?.attr("full-path")
                ?: throw IOException("Not a valid EPUB")
            val opf = xml(opfPath)
            val items = opf.select("manifest > item").associateBy { it.attr("id") }

            // TOC: EPUB 3 nav document first, then EPUB 2 NCX.
            val titles = mutableMapOf<String, String>()
            items.values.firstOrNull { "nav" in it.attr("properties").split(" ") }?.let { nav ->
                val path = resolve(opfPath, nav.attr("href"))
                xml(path).select("nav a[href]").forEach { titles.putIfAbsent(resolve(path, it.attr("href")), it.text()) }
            }
            items.values.firstOrNull { it.attr("media-type") == "application/x-dtbncx+xml" }?.let { ncx ->
                val path = resolve(opfPath, ncx.attr("href"))
                xml(path).select("navPoint").forEach {
                    val src = it.selectFirst("content")?.attr("src") ?: return@forEach
                    titles.putIfAbsent(resolve(path, src), it.selectFirst("navLabel > text")?.text().orEmpty())
                }
            }

            val chapters = opf.select("spine > itemref").mapNotNull { ref ->
                val item = items[ref.attr("idref")] ?: return@mapNotNull null
                val path = resolve(opfPath, item.attr("href"))
                val doc = Jsoup.parse(read(path) ?: return@mapNotNull null)
                val paragraphs = paragraphs(doc.body())
                if (paragraphs.isEmpty()) null
                else Chapter(titles[path] ?: doc.selectFirst("h1, h2")?.text() ?: doc.title(), paragraphs)
            }
            Book(opf.getElementsByTag("dc:title").text().ifBlank { file.nameWithoutExtension }, chapters)
        }
    }

    suspend fun loadWebChapter(url: String): Chapter = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Android) DramaReader").build()
        val (html, base) = http.newCall(request).execute().use {
            if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
            it.body!!.string() to it.request.url.toString()
        }
        val doc = Jsoup.parse(html, base)
        val next = findNext(doc) // before navigation is stripped
        doc.select("script, style, noscript, nav, header, footer, aside, form, iframe, button, " +
            "[class~=(?i)(comment|sidebar|advert|share|related|promo)]").forEach {
            if (it.tagName() !in listOf("html", "body", "article", "main")) it.remove()
        }
        // Score containers by paragraph text, penalising link-heavy blocks.
        val main = doc.select("article, main, div, section").maxByOrNull { el ->
            val text = el.select("> p").sumOf { it.text().length } + el.ownText().length
            text - el.select("> p a").sumOf { it.text().length } * 2
        } ?: doc.body()
        val paragraphs = paragraphs(main).ifEmpty { paragraphs(doc.body()) }
        if (paragraphs.isEmpty()) throw IOException("No readable text (the page may need JavaScript or a login)")
        Chapter(doc.selectFirst("h1")?.text() ?: doc.title(), paragraphs, next)
    }

    private fun findNext(doc: Document): String? {
        val link = doc.selectFirst("link[rel=next], a[rel=next]")
            ?: doc.select("a[href]").firstOrNull {
                Regex("(?i)^\\W*next(\\s+(chapter|part|episode))?\\W*$").matches(it.text().trim())
            }
        return link?.absUrl("href")?.takeIf { it.startsWith("http") && it != doc.location() }
    }

    private fun paragraphs(root: Element): List<String> {
        root.select("br").forEach { it.after("\u2029") }
        // Leaf blocks only, so nested containers are not read twice.
        val leaves = root.select(blocks).filter { el -> el.select(blocks).size == 1 }
        val raw = if (leaves.isEmpty()) listOf(root.wholeText()) else leaves.map { it.wholeText() }
        return raw.flatMap { it.split('\u2029') }
            .map { it.replace(Regex("[\\s\\u00A0]+"), " ").trim() }
            .filter { s -> s.any { it.isLetterOrDigit() } }
    }

    private fun resolve(base: String, href: String): String {
        val clean = URLDecoder.decode(href.substringBefore('#').replace("+", "%2B"), "UTF-8")
        return URI(null, null, "/$base", null).resolve(URI(null, null, clean, null)).path.removePrefix("/")
    }
}
