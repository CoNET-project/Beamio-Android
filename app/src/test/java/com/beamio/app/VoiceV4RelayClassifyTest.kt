package com.beamio.app

import network.conet.chat.EntryFailureKind
import network.conet.chat.EntryTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A 2xx is intercepted only when its body starts with `<`; the content type alone never decides. */
class VoiceV4RelayClassifyTest {
    @Test fun successWithTextHtmlHeaderAndJsonBodyIsNotIntercepted() {
        assertNull(VoiceV4RelayHttp.classify(EntryTransport.HTTP_IP, 200, "text/html", """{"ok":true}"""))
        assertNull(VoiceV4RelayHttp.classify(EntryTransport.HTTPS_DOMAIN, 200, "text/html; charset=utf-8", """{"ok":true}"""))
    }

    @Test fun successWithTextHtmlHeaderAndEmptyBodyIsNotIntercepted() {
        assertNull(VoiceV4RelayHttp.classify(EntryTransport.HTTP_IP, 200, "text/html", ""))
    }

    @Test fun successWhoseBodyStartsWithAngleBracketIsIntercepted() {
        assertEquals(EntryFailureKind.INTERCEPTED,
            VoiceV4RelayHttp.classify(EntryTransport.HTTP_IP, 200, "application/json", "\n  <html>portal</html>"))
    }

    @Test fun redirectStaysRedirect() {
        assertEquals(EntryFailureKind.REDIRECT, VoiceV4RelayHttp.classify(EntryTransport.HTTP_IP, 302, "text/html", ""))
    }
}
