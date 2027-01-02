// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import org.junit.Assert.assertEquals
import org.junit.Test

class AppLogTest {
    @Test fun `masks what opens the NAS or tells where it is`() {
        fun check(expected: String, line: String, nas: String = "") = assertEquals(expected, mask(line, nas))
        check("GET https://***/webapi/query.cgi", "GET https://192-168-1-2.my-nas.direct.quickconnect.to:5001/webapi/query.cgi")
        check("stream https://***/x?_sid=***&id=music_1", "stream https://nas.example.com:5001/x?_sid=AbC-1.2&id=music_1")
        check("no answer from *** or ***", "no answer from 192.168.1.2 or fe80:0:0:0:1:2:3:4")
        check("dns: ***", "dns: my-nas.synology.me")
        check(
            """certificate not valid for name "***"; certificate is only valid for DnsName("***") or DnsName("***")""",
            """certificate not valid for name "192.168.1.2"; certificate is only valid for DnsName("nas.example.com") or DnsName("www.example.com")""",
        )
        check("*** is not known", "My-NAS is not known", nas = "my-nas")
    }

    @Test fun `keeps the rest`() {
        for (line in listOf(
            "12:34:56.789  documents: music_3342 waited 87 ms", "scan: ends, 275 songs in 78.8 s, 286.3 MB downloaded",
            "[rust debug] call: SYNO.AudioStation.Folder list", "app start: app 0.1.0, Android 16", "network: Wi-Fi + VPN",
        )) assertEquals(line, mask(line, ""))
    }
}
