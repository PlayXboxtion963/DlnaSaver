package com.example.dlnasaver;

/** UPnP 设备描述、SCPD、SOAP 响应与事件报文的构造。 */
public final class UpnpXml {
    private UpnpXml() {}

    private static final String XML_HEAD = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\r\n";
    public static final String AVT = "urn:schemas-upnp-org:service:AVTransport:1";
    public static final String CM = "urn:schemas-upnp-org:service:ConnectionManager:1";
    public static final String RC = "urn:schemas-upnp-org:service:RenderingControl:1";

    public static String description(ReceiverState st, String ip) {
        String base = "http://" + ip + ":" + st.httpPort;
        return XML_HEAD
                + "<root xmlns=\"urn:schemas-upnp-org:device-1-0\" xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">"
                + "<specVersion><major>1</major><minor>0</minor></specVersion>"
                + "<URLBase>" + base + "</URLBase>"
                + "<device>"
                + "<deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>"
                + "<friendlyName>" + Util.xmlEscape(st.friendlyName) + "</friendlyName>"
                + "<manufacturer>WorkBuddy</manufacturer>"
                + "<manufacturerURL>https://www.workbuddy.cn</manufacturerURL>"
                + "<modelDescription>DLNA receiver that downloads instead of playing</modelDescription>"
                + "<modelName>DLNASaver</modelName>"
                + "<modelNumber>1.0</modelNumber>"
                + "<serialNumber>00000001</serialNumber>"
                + "<UDN>" + st.udn + "</UDN>"
                + "<UPC>000000000000</UPC>"
                + "<dlna:X_DLNADOC xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">DMR-1.50</dlna:X_DLNADOC>"
                + "<serviceList>"
                + service("AVTransport", "/AVTransport/")
                + service("ConnectionManager", "/ConnectionManager/")
                + service("RenderingControl", "/RenderingControl/")
                + "</serviceList>"
                + "</device></root>";
    }

    private static String service(String name, String path) {
        return "<service>"
                + "<serviceType>urn:schemas-upnp-org:service:" + name + ":1</serviceType>"
                + "<serviceId>urn:upnp-org:serviceId:" + name + "</serviceId>"
                + "<SCPDURL>" + path + "scpd.xml</SCPDURL>"
                + "<controlURL>" + path + "control</controlURL>"
                + "<eventSubURL>" + path + "event</eventSubURL>"
                + "</service>";
    }

    public static String avTransportScpd() { return scpd(AVT, true, false); }
    public static String connectionManagerScpd() { return scpd(CM, false, true); }
    public static String renderingControlScpd() { return scpd(RC, false, false); }

    private static String scpd(String serviceType, boolean av, boolean cm) {
        StringBuilder sb = new StringBuilder(XML_HEAD)
                .append("<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">")
                .append("<specVersion><major>1</major><minor>0</minor></specVersion>")
                .append("<actionList>");
        if (av) {
            action(sb, "SetAVTransportURI", "InstanceID", "in", "A_ARG_TYPE_InstanceID",
                    "CurrentURI", "in", "AVTransportURI", "CurrentURIMetaData", "in", "AVTransportURIMetaData");
            action(sb, "SetNextAVTransportURI", "InstanceID", "in", "A_ARG_TYPE_InstanceID",
                    "NextURI", "in", "AVTransportURI", "NextURIMetaData", "in", "AVTransportURIMetaData");
            action(sb, "GetMediaInfo", "InstanceID", "in", "A_ARG_TYPE_InstanceID",
                    "NrTracks", "out", "NumberOfTracks", "MediaDuration", "out", "CurrentMediaDuration",
                    "CurrentURI", "out", "AVTransportURI", "CurrentURIMetaData", "out", "AVTransportURIMetaData",
                    "NextURI", "out", "NextAVTransportURI", "NextURIMetaData", "out", "NextAVTransportURIMetaData",
                    "PlayMedium", "out", "PlaybackStorageMedium", "RecordMedium", "out", "RecordStorageMedium",
                    "WriteStatus", "out", "RecordMediumWriteStatus");
            action(sb, "GetTransportInfo", "InstanceID", "in", "A_ARG_TYPE_InstanceID",
                    "CurrentTransportState", "out", "TransportState",
                    "CurrentTransportStatus", "out", "TransportStatus", "CurrentSpeed", "out", "TransportPlaySpeed");
            action(sb, "GetPositionInfo", "InstanceID", "in", "A_ARG_TYPE_InstanceID",
                    "Track", "out", "CurrentTrack", "TrackDuration", "out", "CurrentTrackDuration",
                    "TrackMetaData", "out", "AVTransportURIMetaData", "TrackURI", "out", "AVTransportURI",
                    "RelTime", "out", "RelativeTimePosition", "AbsTime", "out", "AbsoluteTimePosition",
                    "RelCount", "out", "RelativeCounterPosition", "AbsCount", "out", "AbsoluteCounterPosition");
            action(sb, "GetDeviceCapabilities", "InstanceID", "in", "A_ARG_TYPE_InstanceID",
                    "PlayMedia", "out", "PossiblePlaybackStorageMedia", "RecMedia", "out", "PossibleRecordStorageMedia",
                    "RecQualityModes", "out", "PossibleRecordQualityModes");
            action(sb, "GetTransportSettings", "InstanceID", "in", "A_ARG_TYPE_InstanceID",
                    "PlayMode", "out", "CurrentPlayMode", "RecQualityMode", "out", "CurrentRecordQualityMode");
            action(sb, "Stop", "InstanceID", "in", "A_ARG_TYPE_InstanceID");
            action(sb, "Play", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "Speed", "in", "TransportPlaySpeed");
            action(sb, "Pause", "InstanceID", "in", "A_ARG_TYPE_InstanceID");
            action(sb, "Seek", "InstanceID", "in", "A_ARG_TYPE_InstanceID",
                    "Unit", "in", "A_ARG_TYPE_SeekMode", "Target", "in", "A_ARG_TYPE_SeekTarget");
            action(sb, "Next", "InstanceID", "in", "A_ARG_TYPE_InstanceID");
            action(sb, "Previous", "InstanceID", "in", "A_ARG_TYPE_InstanceID");
            action(sb, "SetPlayMode", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "NewPlayMode", "in", "CurrentPlayMode");
            action(sb, "GetCurrentTransportActions", "InstanceID", "in", "A_ARG_TYPE_InstanceID",
                    "Actions", "out", "CurrentTransportActions");
        } else if (cm) {
            action(sb, "GetProtocolInfo", "Source", "out", "SourceProtocolInfo", "Sink", "out", "SinkProtocolInfo");
            action(sb, "GetCurrentConnectionIDs", "ConnectionIDs", "out", "CurrentConnectionIDs");
            action(sb, "GetCurrentConnectionInfo", "ConnectionID", "in", "A_ARG_TYPE_ConnectionID",
                    "RcsID", "out", "A_ARG_TYPE_RcsID", "AVTransportID", "out", "A_ARG_TYPE_AVTransportID",
                    "ProtocolInfo", "out", "A_ARG_TYPE_ProtocolInfo", "PeerConnectionManager", "out", "A_ARG_TYPE_ConnectionManager",
                    "PeerConnectionID", "out", "A_ARG_TYPE_ConnectionID", "Direction", "out", "A_ARG_TYPE_Direction",
                    "Status", "out", "A_ARG_TYPE_ConnectionStatus");
        } else {
            action(sb, "GetVolume", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "Channel", "in", "A_ARG_TYPE_Channel",
                    "CurrentVolume", "out", "Volume");
            action(sb, "SetVolume", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "Channel", "in", "A_ARG_TYPE_Channel",
                    "DesiredVolume", "in", "Volume");
            action(sb, "GetMute", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "Channel", "in", "A_ARG_TYPE_Channel",
                    "CurrentMute", "out", "Mute");
            action(sb, "SetMute", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "Channel", "in", "A_ARG_TYPE_Channel",
                    "DesiredMute", "in", "Mute");
        }
        sb.append("</actionList><serviceStateTable>");
        stateVar(sb, "TransportState", "string", new String[]{"STOPPED", "PLAYING", "TRANSITIONING", "PAUSED_PLAYBACK", "NO_MEDIA_PRESENT"});
        stateVar(sb, "TransportStatus", "string", new String[]{"OK", "ERROR_OCCURRED"});
        stateVar(sb, "TransportPlaySpeed", "string", new String[]{"1"});
        stateVar(sb, "CurrentPlayMode", "string", new String[]{"NORMAL", "SHUFFLE", "REPEAT_ONE", "REPEAT_ALL"});
        stateVar(sb, "LastChange", "string", null);
        stateVar(sb, "AVTransportURI", "string", null);
        stateVar(sb, "AVTransportURIMetaData", "string", null);
        stateVar(sb, "NextAVTransportURI", "string", null);
        stateVar(sb, "NextAVTransportURIMetaData", "string", null);
        stateVar(sb, "NumberOfTracks", "ui4", null);
        stateVar(sb, "CurrentTrack", "ui4", null);
        stateVar(sb, "CurrentTrackDuration", "string", null);
        stateVar(sb, "CurrentMediaDuration", "string", null);
        stateVar(sb, "RelativeTimePosition", "string", null);
        stateVar(sb, "AbsoluteTimePosition", "string", null);
        stateVar(sb, "RelativeCounterPosition", "i4", null);
        stateVar(sb, "AbsoluteCounterPosition", "i4", null);
        stateVar(sb, "A_ARG_TYPE_InstanceID", "ui4", null);
        stateVar(sb, "A_ARG_TYPE_SeekMode", "string", null);
        stateVar(sb, "A_ARG_TYPE_SeekTarget", "string", null);
        stateVar(sb, "CurrentTransportActions", "string", null);
        stateVar(sb, "PlaybackStorageMedium", "string", null);
        stateVar(sb, "RecordStorageMedium", "string", null);
        stateVar(sb, "RecordMediumWriteStatus", "string", null);
        stateVar(sb, "PossiblePlaybackStorageMedia", "string", null);
        stateVar(sb, "PossibleRecordStorageMedia", "string", null);
        stateVar(sb, "PossibleRecordQualityModes", "string", null);
        stateVar(sb, "CurrentRecordQualityMode", "string", null);
        stateVar(sb, "SourceProtocolInfo", "string", null);
        stateVar(sb, "SinkProtocolInfo", "string", null);
        stateVar(sb, "CurrentConnectionIDs", "string", null);
        stateVar(sb, "A_ARG_TYPE_ConnectionID", "i4", null);
        stateVar(sb, "A_ARG_TYPE_RcsID", "i4", null);
        stateVar(sb, "A_ARG_TYPE_AVTransportID", "i4", null);
        stateVar(sb, "A_ARG_TYPE_ProtocolInfo", "string", null);
        stateVar(sb, "A_ARG_TYPE_ConnectionManager", "string", null);
        stateVar(sb, "A_ARG_TYPE_Direction", "string", null);
        stateVar(sb, "A_ARG_TYPE_ConnectionStatus", "string", null);
        stateVar(sb, "A_ARG_TYPE_Channel", "string", null);
        stateVar(sb, "Volume", "ui2", null);
        stateVar(sb, "Mute", "boolean", null);
        sb.append("</serviceStateTable></scpd>");
        return sb.toString();
    }

    /** args 为 (name, direction, relatedStateVariable) 三元组。 */
    private static void action(StringBuilder sb, String name, String... args) {
        sb.append("<action><name>").append(name).append("</name><argumentList>");
        for (int i = 0; i + 2 < args.length; i += 3) {
            sb.append("<argument><name>").append(args[i]).append("</name><direction>")
                    .append(args[i + 1]).append("</direction><relatedStateVariable>")
                    .append(args[i + 2]).append("</relatedStateVariable></argument>");
        }
        sb.append("</argumentList></action>");
    }

    private static void stateVar(StringBuilder sb, String name, String type, String[] allowed) {
        sb.append("<stateVariable sendEvents=\"").append(name.equals("LastChange") ? "yes" : "no")
                .append("\"><name>").append(name).append("</name><dataType>").append(type).append("</dataType>");
        if (allowed != null) {
            sb.append("<allowedValueList>");
            for (String a : allowed) sb.append("<allowedValue>").append(a).append("</allowedValue>");
            sb.append("</allowedValueList>");
        }
        sb.append("</stateVariable>");
    }

    public static String soapResponse(String serviceType, String action, String inner) {
        return XML_HEAD + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>"
                + "<u:" + action + "Response xmlns:u=\"" + serviceType + "\">"
                + (inner == null ? "" : inner)
                + "</u:" + action + "Response></s:Body></s:Envelope>";
    }

    public static String soapFault(String faultCode, String detail) {
        return XML_HEAD + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\">"
                + "<s:Body><s:Fault><faultcode>s:" + faultCode + "</faultcode>"
                + "<faultstring>UPnPError</faultstring><detail>"
                + "<UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>401</errorCode>"
                + "<errorDescription>" + Util.xmlEscape(detail) + "</errorDescription>"
                + "</UPnPError></detail></s:Fault></s:Body></s:Envelope>";
    }

    public static String lastChangeEvent(ReceiverState st) {
        boolean active = st.isSessionActive();
        String dur = active ? Util.formatHms(st.trackDurationMs) : "00:00:00";
        String pos = Util.formatHms(st.positionMs());
        String meta = Util.xmlEscape(st.currentMetaData);
        String uri = Util.xmlEscape(st.currentUri);
        String evt = "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/AVT/\">"
                + "<InstanceID val=\"0\">"
                + "<TransportState val=\"" + st.transportState + "\"/>"
                + "<TransportStatus val=\"" + st.transportStatus + "\"/>"
                + "<CurrentURI val=\"" + uri + "\"/>"
                + "<CurrentURIMetaData val=\"" + meta + "\"/>"
                + "<CurrentTrack val=\"" + (active ? "1" : "0") + "\"/>"
                + "<CurrentTrackDuration val=\"" + dur + "\"/>"
                + "<CurrentTrackURI val=\"" + uri + "\"/>"
                + "<CurrentTrackMetaData val=\"" + meta + "\"/>"
                + "<RelativeTimePosition val=\"" + pos + "\"/>"
                + "<AbsoluteTimePosition val=\"" + pos + "\"/>"
                + "</InstanceID></Event>";
        return XML_HEAD + "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">"
                + "<e:property><LastChange>" + Util.xmlEscape(evt)
                + "</LastChange></e:property></e:propertyset>";
    }
}
