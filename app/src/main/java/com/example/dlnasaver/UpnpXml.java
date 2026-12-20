package com.example.dlnasaver;

/** UPnP 设备描述、SCPD、SOAP 响应与事件报文的构造。 */
public final class UpnpXml {
    private UpnpXml() {}

    private static final String XML_HEAD = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\r\n";
    /** 与真实 MediaRenderer(upmpdcli) 的 GetProtocolInfo Sink 逐项一致：纯音频渲染器。 */
    public static final String SINK_PROTOCOLS =
            "http-get:*:audio/L16:DLNA.ORG_PN=LPCM,http-get:*:application/flac:*,http-get:*:application/x-flac:*,"
                    + "http-get:*:application/ogg:*,http-get:*:application/vnd.apple.mpegurl:*,"
                    + "http-get:*:application/x-mpegurl:*,http-get:*:audio/flac:*,http-get:*:audio/x-flac:*,"
                    + "http-get:*:audio/aac:*,http-get:*:audio/x-aiff:*,http-get:*:audio/aif:*,http-get:*:audio/aiff:*,"
                    + "http-get:*:audio/dff:*,http-get:*:audio/x-dff:*,http-get:*:audio/dsd:*,http-get:*:audio/x-dsd:*,"
                    + "http-get:*:audio/dsf:*,http-get:*:audio/x-dsf:*,http-get:*:audio/m4a:*,http-get:*:audio/x-m4a:*,"
                    + "http-get:*:audio/matroska:*,http-get:*:audio/x-matroska:*,http-get:*:audio/mp1:*,"
                    + "http-get:*:audio/mp3:*,http-get:*:audio/mp4:*,http-get:*:audio/mpeg:*,http-get:*:audio/x-mpeg:*,"
                    + "http-get:*:audio/ogg:*,http-get:*:audio/vorbis:*,http-get:*:audio/x-ape:*,http-get:*:audio/ape:*,"
                    + "http-get:*:audio/x-monkeys-audio:*,http-get:*:audio/wav:*,http-get:*:audio/x-wav:*,"
                    + "http-get:*:audio/wave:*,http-get:*:audio/x-ms-wma:*,http-get:*:audio/x-ogg:*,"
                    + "http-get:*:audio/x-scpls:*,http-get:*:audio/x-vorbis+ogg:*,http-get:*:audio/x-vorbis:*,"
                    + "http-get:*:audio/x-wavpack:*,http-get:*:video/mp4:*";
    public static final String AVT = "urn:schemas-upnp-org:service:AVTransport:1";
    public static final String CM = "urn:schemas-upnp-org:service:ConnectionManager:1";
    public static final String RC = "urn:schemas-upnp-org:service:RenderingControl:1";

    public static String description(ReceiverState st, String ip) {
        String base = "http://" + ip + ":" + st.httpPort;
        return XML_HEAD
                + "<root xmlns=\"urn:schemas-upnp-org:device-1-0\" xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">"
                + "<specVersion><major>1</major><minor>1</minor></specVersion>"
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
                .append("<specVersion><major>1</major><minor>1</minor></specVersion>")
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
        boolean events = name.equals("LastChange") || name.equals("SourceProtocolInfo")
                || name.equals("SinkProtocolInfo") || name.equals("CurrentConnectionIDs");
        sb.append("<stateVariable sendEvents=\"").append(events ? "yes" : "no")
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

    /** 按订阅的服务返回正确的 GENA 事件；控制点会分别订阅 AVTransport / RenderingControl / ConnectionManager。 */
    public static String eventFor(String service, ReceiverState st) {
        if ("RC".equals(service)) return renderingControlEvent();
        if ("CM".equals(service)) return connectionManagerEvent();
        return lastChangeInitial(st);
    }

    /**
     * 增量 LastChange 事件。真实 DMR(upmpdcli) 抓包确认：只在状态变化时发变化的那几个变量，
     * 且命名空间是 urn:schemas-upnp-org:metadata-1-0/AVT_RCS；
     * 不会每次把全套变量（含空的 AVTransportURI / TrackMetaData）重发一遍。
     * 返回 null 表示该次无需发送事件。
     */
    public static String deltaEvent(String kind, ReceiverState st) {
        String body;
        switch (kind == null ? "" : kind) {
            case "load":
                body = "<AVTransportURI val=\"" + Util.xmlEscape(st.currentUri) + "\"/>"
                        + "<CurrentTrackURI val=\"" + Util.xmlEscape(st.currentUri) + "\"/>";
                break;
            case "play": {
                String dur = Util.formatHms(st.trackDurationMs);
                body = "<PlaybackStorageMedium val=\"HDD\"/>"
                        + "<TransportState val=\"PLAYING\"/>"
                        + "<CurrentTransportActions val=\"Next,Previous,Pause,Stop,Seek\"/>"
                        + "<CurrentMediaDuration val=\"" + dur + "\"/>"
                        + "<CurrentTrackDuration val=\"" + dur + "\"/>";
                break;
            }
            case "stop":
                body = "<TransportState val=\"STOPPED\"/>"
                        + "<CurrentTransportActions val=\"Next,Previous,Play\"/>"
                        + "<PlaybackStorageMedium val=\"NONE\"/>"
                        + "<AVTransportURI val=\"\"/><CurrentTrackURI val=\"\"/>";
                break;
            case "seek":
                body = "<RelativeTimePosition val=\"" + Util.formatHms(st.positionMs()) + "\"/>";
                break;
            default:
                return null; // tick 等无需事件：upmpdcli 不周期广播
        }
        String evt = "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/AVT_RCS\">"
                + "<InstanceID val=\"0\">" + body + "</InstanceID></Event>";
        return XML_HEAD + "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">"
                + "<e:property><LastChange>" + Util.xmlEscape(evt)
                + "</LastChange></e:property></e:propertyset>";
    }

    /** RenderingControl 的 LastChange：音量/静音，命名空间是 RCS/ 而不是 AVT/。 */
    private static String renderingControlEvent() {
        String evt = "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/RCS/\">"
                + "<InstanceID val=\"0\">"
                + "<Volume val=\"50\" channel=\"Master\"/>"
                + "<Mute val=\"0\" channel=\"Master\"/>"
                + "</InstanceID></Event>";
        return XML_HEAD + "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">"
                + "<e:property><LastChange>" + Util.xmlEscape(evt)
                + "</LastChange></e:property></e:propertyset>";
    }

    /** ConnectionManager 的三个事件化状态变量（不是 LastChange）。 */
    private static String connectionManagerEvent() {
        return XML_HEAD + "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">"
                + "<e:property><SourceProtocolInfo></SourceProtocolInfo></e:property>"
                + "<e:property><SinkProtocolInfo>" + Util.xmlEscape(SINK_PROTOCOLS)
                + "</SinkProtocolInfo></e:property>"
                + "<e:property><CurrentConnectionIDs>0</CurrentConnectionIDs></e:property>"
                + "</e:propertyset>";
    }

    /** 订阅时的初始 LastChange：与 upmpdcli 抓包逐项一致（AVT_RCS 命名空间、无 URI 变量）。 */
    public static String lastChangeInitial(ReceiverState st) {
        boolean active = st.isSessionActive();
        String dur = active ? Util.formatHms(st.trackDurationMs) : "00:00:00";
        String pos = Util.formatHms(st.positionMs());
        String actions = active ? "Next,Previous,Pause,Stop,Seek" : "Next,Previous,Play";
        String evt = "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/AVT_RCS\">"
                + "<InstanceID val=\"0\">"
                + "<CurrentRecordQualityMode val=\"NOT_IMPLEMENTED\"/>"
                + "<CurrentPlayMode val=\"NORMAL\"/>"
                + "<RecordStorageMedium val=\"NOT_IMPLEMENTED\"/>"
                + "<PlaybackStorageMedium val=\"" + (active ? "HDD" : "NONE") + "\"/>"
                + "<PossibleRecordStorageMedia val=\"NOT_IMPLEMENTED\"/>"
                + "<PossiblePlaybackStorageMedia val=\"HDD,NETWORK\"/>"
                + "<AbsoluteTimePosition val=\"" + pos + "\"/>"
                + "<TransportState val=\"" + st.transportState + "\"/>"
                + "<PossibleRecordQualityModes val=\"NOT_IMPLEMENTED\"/>"
                + "<RecordMediumWriteStatus val=\"NOT_IMPLEMENTED\"/>"
                + "<CurrentTransportActions val=\"" + actions + "\"/>"
                + "<RelativeCounterPosition val=\"0\"/>"
                + "<TransportStatus val=\"" + st.transportStatus + "\"/>"
                + "<TransportPlaySpeed val=\"1\"/>"
                + "<CurrentTrack val=\"1\"/>"
                + "<CurrentMediaDuration val=\"" + dur + "\"/>"
                + "<NumberOfTracks val=\"1\"/>"
                + "<CurrentTrackDuration val=\"" + dur + "\"/>"
                + "<AbsoluteCounterPosition val=\"0\"/>"
                + "<RelativeTimePosition val=\"" + pos + "\"/>"
                + "</InstanceID></Event>";
        return XML_HEAD + "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">"
                + "<e:property><LastChange>" + Util.xmlEscape(evt)
                + "</LastChange></e:property></e:propertyset>";
    }
}
