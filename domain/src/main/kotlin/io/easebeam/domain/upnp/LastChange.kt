package io.easebeam.domain.upnp

import io.easebeam.domain.cast.TransportState

/**
 * GENA 事件 payload 构造。
 *
 * UPnP 的经典"套娃"设计：LastChange 的 val 属性里塞的是一整段被转义的 XML（Event）。
 * 必须转义，否则 sender 的解析器直接报错。
 */
object LastChange {

    /** AVTransport 的 LastChange 事件 */
    fun avt(
        state: TransportState,
        uri: String?,
        uriMetadata: String?,
        title: String?,
        durationMs: Long,
        positionMs: Long,
        actions: List<String>,
    ): String {
        val inner = buildString {
            append("<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/AVT/\">")
            append(instance("TransportState", state.upnpValue, "string"))
            append(instance("TransportStatus", "OK", "string"))
            append(instance("TransportPlaySpeed", "1", "string"))
            append(instance("AVTransportURI", uri ?: "", "string"))
            append(instance("AVTransportURIMetaData", uriMetadata ?: "", "string"))
            append(instance("CurrentTrack", "1", "ui4"))
            append(instance("CurrentTrackDuration", UpnpTime.formatMs(durationMs), "string"))
            append(instance("CurrentMediaDuration", UpnpTime.formatMs(durationMs), "string"))
            append(instance("CurrentTrackURI", uri ?: "", "string"))
            append(instance("CurrentTrackMetaData", uriMetadata ?: "", "string"))
            append(instance("RelativeTimePosition", UpnpTime.formatMs(positionMs), "string"))
            append(instance("AbsoluteTimePosition", UpnpTime.formatMs(positionMs), "string"))
            append(instance("CurrentTransportActions", actions.joinToString(","), "string"))
            append("</Event>")
        }
        return propertyset("<LastChange val=\"${escape(inner)}\"></LastChange>")
    }

    /** RenderingControl 的音量事件（音量 0-100） */
    fun rcs(volume: Int, mute: Boolean): String {
        val inner = buildString {
            append("<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/RCS/\">")
            append(instance("Volume", volume.toString(), "ui2", mapOf("channel" to "Master")))
            append(instance("Mute", if (mute) "1" else "0", "boolean", mapOf("channel" to "Master")))
            append("</Event>")
        }
        return propertyset("<LastChange val=\"${escape(inner)}\"></LastChange>")
    }

    private fun propertyset(lastChangeXml: String): String {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">" +
            "<e:property>$lastChangeXml</e:property>" +
            "</e:propertyset>"
    }

    private fun instance(name: String, value: String, type: String, attrs: Map<String, String> = emptyMap()): String {
        val extraAttrs = attrs.entries.joinToString("") { " ${it.key}=\"${escape(it.value)}\"" }
        return "<InstanceID val=\"0\"><$name val=\"${escape(value)}\"$extraAttrs/></InstanceID>"
    }

    fun escape(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&apos;")
}
