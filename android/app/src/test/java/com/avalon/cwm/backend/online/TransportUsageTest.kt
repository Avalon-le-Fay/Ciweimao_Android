package com.avalon.cwm.backend.online

import com.avalon.cwm.backend.online.latest.OfficialNativeUnavailableException
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class TransportUsageTest {
    @Test fun loadFailureReportsFallbackEvenIfTheSecondTransportAlsoFails() {
        val usage = TransportUsage()
        assertNull(usage.backend)
        assertEquals("ok", usage.dispatch(true, { throw OfficialNativeUnavailableException("fixture") }, { "ok" }))
        assertEquals(CIWEIMAO_TRANSPORT_OKHTTP, usage.backend)
        usage.dispatch(true, { "native" }, { error("unexpected") })
        assertEquals(CIWEIMAO_TRANSPORT_OFFICIAL_NATIVE, usage.backend)
        assertThrows(IOException::class.java) {
            usage.dispatch(true, { throw OfficialNativeUnavailableException("fixture") }, { throw IOException() })
        }
        assertEquals(CIWEIMAO_TRANSPORT_OKHTTP, usage.backend)
    }

    @Test fun ordinaryNetworkErrorDoesNotTriggerAnotherRequest() {
        val usage = TransportUsage()
        assertThrows(IOException::class.java) {
            usage.dispatch(true, { throw IOException() }, { error("unexpected") })
        }
        assertEquals(CIWEIMAO_TRANSPORT_OFFICIAL_NATIVE, usage.backend)
    }
}
