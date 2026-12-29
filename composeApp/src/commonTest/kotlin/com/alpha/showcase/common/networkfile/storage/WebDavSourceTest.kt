package com.alpha.showcase.common.networkfile.storage

import com.alpha.showcase.common.networkfile.storage.remote.WebDav
import com.alpha.showcase.common.networkfile.storage.remote.RemoteApi
import com.alpha.showcase.common.networkfile.storage.remote.Smb
import com.alpha.showcase.common.networkfile.util.StorageSourceSerializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WebDavSourceTest {

    @Test
    fun cacheIdentityIncludesCreationTimeEvenWhenSerializedImmediately() {
        val json = StorageSourceSerializer.sourceJson
        repeat(5) {
            val webDav = WebDav(url = "https://example.test", user = "", passwd = "", name = "dav")
            assertTrue("addTime" in json.encodeToString(RemoteApi.serializer(), webDav))
            val smb = Smb(host = "example.test", user = "", passwd = "", name = "smb")
            assertTrue("addTime" in json.encodeToString(RemoteApi.serializer(), smb))
        }
    }

    @Test
    fun httpsUrlKeepsItsSchemeHostAndExplicitPort() {
        val source = WebDav(
            url = "https://dav.example.test:8443/photos",
            user = "user",
            passwd = "password",
            name = "dav",
        )

        assertEquals("dav.example.test", source.host)
        assertEquals(8443, source.port)
    }

    @Test
    fun schemeLessUrlStillDefaultsToHttp() {
        val source = WebDav(
            url = "dav.example.test:8080/photos",
            user = "user",
            passwd = "password",
            name = "dav",
        )

        assertEquals("dav.example.test", source.host)
        assertEquals(8080, source.port)
    }
}
