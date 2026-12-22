package fr.codafine.suisuinian

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** A built site opened as a file: "/styles.css" must point to the site folder, with a version against the cache. */
class RootPathsTest {
    @Test fun localFilesPointToDiskWithTheirVersion() {
        val dist = Files.createTempDirectory("cc-site").toFile()
        val css = File(dist, "styles.css").apply { writeText("body{}") }
        val logo = File(dist, "logo.svg").apply { writeText("<svg/>") }
        val page = File(dist, "guides/un-guide").apply { mkdirs() }
        val pic = File(page, "local.png").apply { writeText("png") }
        val html = """<html><head><link rel="stylesheet" href="/styles.css?x=2"><link rel="icon" href="//cdn.example/x.ico">
            <link rel="stylesheet" href="https://fonts.example/f.css"><script src="/missing.js"></script></head>
            <body><img src="/logo.svg"><a href="/guides/">Guides</a><img src="local.png"></body></html>"""
        val doc = HtmlPreview.annotate(html, File(page, "index.html").toURI().toString())
        val used = HtmlPreview.fixRootPaths(doc, page)
        fun v(f: File) = f.toURI().toString() + "?v=" + f.lastModified()
        assertEquals(v(css) + "&x=2", doc.selectFirst("link[rel=stylesheet]")!!.attr("href"))
        assertEquals("//cdn.example/x.ico", doc.selectFirst("link[rel=icon]")!!.attr("href"))      // other host
        assertEquals("https://fonts.example/f.css", doc.select("link[rel=stylesheet]")[1].attr("href"))
        assertEquals("/missing.js", doc.selectFirst("script")!!.attr("src"))                        // found nowhere
        assertEquals(v(logo), doc.select("img")[0].attr("src"))
        assertEquals(v(pic), doc.select("img")[1].attr("src"))                                      // relative: page folder
        assertEquals("/guides/", doc.selectFirst("a")!!.attr("href"))                               // links: untouched
        assertEquals(setOf(css, logo, pic).map { it.canonicalFile }.toSet(), used.toSet())
    }
}
