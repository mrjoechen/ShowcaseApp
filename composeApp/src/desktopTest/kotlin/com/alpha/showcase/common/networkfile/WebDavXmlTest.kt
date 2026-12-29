package com.alpha.showcase.common.networkfile

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class WebDavXmlTest {
    private val self = entry("/photos/", "<D:collection/>")
    private val photo = entry("/photos/a.jpg")

    private fun entry(href: String, type: String = "", status: String = "200 OK") =
        """<D:response><D:href>$href</D:href><D:propstat><D:prop>
          <D:resourcetype>$type</D:resourcetype></D:prop>
          <D:status>HTTP/1.1 $status</D:status></D:propstat></D:response>"""

    private fun listing(entries: String, httpStatus: Int = 207): List<WebDavFile> = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val bytes = """<D:multistatus xmlns:D="DAV:">$entries</D:multistatus>""".toByteArray()
            exchange.sendResponseHeaders(httpStatus, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        try {
            WebDavClient("http://127.0.0.1:${server.address.port}", "user", "password").use {
                it.listFiles("/photos")
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun selfIsIdentifiedByPathIncludingWhenAChildDirectoryComesFirst() {
        val child = entry("/photos/album/", "<D:collection/>")
        assertEquals(listOf("/photos/album/", "/photos/a.jpg"), listing(child + photo + self).map { it.path })
        assertEquals(emptyList(), listing(self))
    }

    @Test fun emptyMultistatusDoesNotProveTheDirectoryIsEmpty() {
        assertFails { listing("") }
    }

    @Test fun explicitServerErrorInvalidatesEvenAWellFormedListOfPhotos() {
        val error = "<D:error><D:number-of-matches-within-limits/></D:error>"
        assertFails { listing(self + photo + error) }
        assertFails { listing(self + photo.replace("</D:response>", "$error</D:response>")) }
    }

    @Test fun aPartialReplyFromAnotherDirectoryCannotConfirmDeletions() {
        assertFails { listing(entry("/other/", "<D:collection/>")) }
        assertEquals(listOf("/photos/a.jpg"), listing(
            entry("https://dav.example.test/%70hotos/", "<D:collection/>") + photo
        ).map { it.path })
    }

    @Test fun partialHttpResponseCannotReplaceThePlaylist() {
        assertFails { listing(self + photo, httpStatus = 206) }
    }

    @Test fun rejectsFailedEntriesInsideAnOtherwiseSuccessfulMultiStatus() {
        for (status in listOf("403 Forbidden", "404 Not Found", "503 Service Unavailable", "bad")) {
            assertFails(status) { listing(self + photo + entry("/photos/inaccessible/", status = status)) }
        }
        val failedResource = """<D:response><D:href>/photos/hidden/</D:href>
            <D:status>HTTP/1.1 423 Locked</D:status></D:response>"""
        assertFails { listing(self + photo + failedResource) }
        assertFails { listing(self + entry("")) }
    }

    @Test fun validResourceWithMissingOptionalPropertyRemainsPlayable() {
        val missingEtag = """<D:propstat><D:prop><D:getetag/></D:prop>
            <D:status>HTTP/1.1 404 Not Found</D:status></D:propstat>"""
        val mixed = photo.replace("</D:response>", "$missingEtag</D:response>")
        assertEquals(listOf("/photos/a.jpg"), listing(self + mixed).map { it.path })
    }

    @Test
    fun initializesXmlAndDecodesPropfindResponse() {
        // Exercise WebDAV's actual XML configuration with the desktop runtime
        // dependencies: mixed xmlutil core/serialization versions fail at init.
        val client = WebDavClient("https://dav.example.test", "user", "password")
        val result = client.xml.decodeFromString(
            Multistatus.serializer(),
            """
                <D:multistatus xmlns:D="DAV:">
                  <D:response>
                    <D:href>/photos/</D:href>
                    <D:propstat>
                      <D:prop>
                        <D:displayname>photos</D:displayname>
                        <D:resourcetype><D:collection/></D:resourcetype>
                      </D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                  <D:response>
                    <D:href>/photos/sunset.jpg</D:href>
                    <D:propstat>
                      <D:prop>
                        <D:displayname>sunset.jpg</D:displayname>
                        <D:resourcetype/>
                        <D:getcontenttype>image/jpeg</D:getcontenttype>
                        <D:getcontentlength>1234</D:getcontentlength>
                      </D:prop>
                      <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent(),
        )

        assertEquals(2, result.responses.size)
        assertNotNull(result.responses[0].propstats.single().prop.resourcetype?.collection)
        val photo = result.responses[1]
        assertEquals("/photos/sunset.jpg", photo.href)
        val prop = photo.propstats.single().prop
        assertEquals("sunset.jpg", prop.displayname)
        assertNull(assertNotNull(prop.resourcetype).collection)
        assertEquals("image/jpeg", prop.getcontenttype)
        assertEquals("1234", prop.getcontentlength)
        client.close()
    }
}
