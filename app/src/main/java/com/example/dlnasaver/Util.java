package com.example.dlnasaver;

import android.content.Context;
import android.content.SharedPreferences;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Enumeration;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 通用小工具：IP、XML/DIDL 解析、文件名、时间格式化。 */
public final class Util {
    private Util() {}

    public static String getUdn(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences("dlnasaver", Context.MODE_PRIVATE);
        String u = sp.getString("udn", null);
        if (u == null) {
            u = "uuid:" + UUID.randomUUID().toString();
            sp.edit().putString("udn", u).apply();
        }
        return u;
    }

    /**
     * 取用于 SSDP LOCATION / URLBase 的局域网 IPv4（每次调用重新读取，便于应对 WiFi 切换）。
     *
     * 必须只取真正的 WLAN/以太网地址：手机上常有 VPN 虚拟网关（如 vgate0 172.30.240.28/32），
     * 若被选中，LOCATION 会指向一个其他设备不可达的地址，控制点（网易云）就会
     * 一律报「DLNA 设备已被其他设备占用」。因此排除隧道/虚拟接口与 /32 点对点地址，
     * 且优先返回 wlan/eth 上的地址。
     */
    public static String getLocalIpv4() {
        String fallback = null;
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                String name = ni.getName();
                if (name == null) continue;
                String n = name.toLowerCase(Locale.US);
                if (isTunnelOrVirtual(n)) continue;
                boolean preferred = n.startsWith("wlan") || n.startsWith("eth") || n.startsWith("wlp");
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()
                            || a.isLinkLocalAddress()) continue;
                    short prefix = ia.getNetworkPrefixLength();
                    // /32（或非法前缀）是点对点隧道地址，局域网内不可达
                    if (prefix < 8 || prefix > 30) continue;
                    String ip = a.getHostAddress();
                    if (ip == null || !isPrivate(ip)) continue;
                    if (preferred) return ip;
                    if (fallback == null) fallback = ip;
                }
            }
        } catch (Exception ignored) {}
        return fallback == null ? "127.0.0.1" : fallback;
    }

    private static boolean isTunnelOrVirtual(String n) {
        String[] bad = {"tun", "ppp", "rmnet", "ccmni", "vgate", "ifb", "dummy", "sit",
                "gre", "ip6tnl", "vti", "ovnet", "p2p", "wifi-aware", "erspan", "gretap"};
        for (String b : bad) if (n.startsWith(b)) return true;
        return false;
    }

    private static boolean isPrivate(String ip) {
        return ip.startsWith("192.168.") || ip.startsWith("10.") || isPrivate172(ip);
    }

    private static boolean isPrivate172(String ip) {
        if (!ip.startsWith("172.")) return false;
        try {
            int second = Integer.parseInt(ip.split("\\.")[1]);
            return second >= 16 && second <= 31;
        } catch (Exception e) { return false; }
    }

    public static String xmlEscape(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    public static String xmlUnescape(String s) {
        if (s == null) return "";
        String r = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&apos;", "'").replace("&amp;", "&");
        return decodeNumericEntities(r);
    }

    /** 解码 &#35302; / &#x89E6; 这类 XML 数字字符引用（部分控制点把中文歌名这样编码）。 */
    private static String decodeNumericEntities(String s) {
        if (s.indexOf("&#") < 0) return s;
        Matcher m = Pattern.compile("&#(x[0-9a-fA-F]+|[0-9]+);").matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String g = m.group(1);
            String rep = m.group();
            try {
                int cp = (g.charAt(0) == 'x' || g.charAt(0) == 'X')
                        ? Integer.parseInt(g.substring(1), 16) : Integer.parseInt(g);
                if (cp > 0 && cp <= 0x10FFFF && Character.isValidCodePoint(cp)) {
                    rep = new String(Character.toChars(cp));
                }
            } catch (Exception ignored) {}
            m.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** 反复反转义，应对 SOAP 里嵌套 DIDL-Lite 被多层转义的情况（最多 4 层）。 */
    public static String unescapeDeep(String s) {
        if (s == null || s.isEmpty()) return "";
        String r = s;
        for (int i = 0; i < 4; i++) {
            String n = xmlUnescape(r);
            if (n.equals(r)) break;
            r = n;
        }
        return r;
    }

    /** 忽略命名空间前缀，从 XML 中取某个标签的文本内容。 */
    public static String extractTag(String xml, String name) {
        if (xml == null) return "";
        String n = Pattern.quote(name);
        Matcher m = Pattern.compile("(?is)<(?:[\\w.-]+:)?" + n + "[^>]*>(.*?)</(?:[\\w.-]+:)?" + n + "\\s*>")
                .matcher(xml);
        return m.find() ? xmlUnescape(m.group(1).trim()) : "";
    }

    /** 从可能被多层转义的 XML 片段中取标签文本，并彻底还原实体。 */
    public static String extractTagDeep(String xml, String name) {
        String cur = xml;
        for (int i = 0; i < 4; i++) {
            String v = extractTag(cur, name);
            if (!v.isEmpty()) return unescapeDeep(v);
            String next = xmlUnescape(cur);
            if (next.equals(cur)) break;
            cur = next;
        }
        return "";
    }

    /** 取标签开始部分上的某个属性（忽略命名空间前缀）。 */
    public static String extractAttr(String xml, String tag, String attr) {
        if (xml == null) return "";
        Matcher m = Pattern.compile("(?is)<(?:[\\w.-]+:)?" + Pattern.quote(tag) + "\\b[^>]*>")
                .matcher(xml);
        if (!m.find()) return "";
        Matcher a = Pattern.compile("(?is)(?:[\\w.-]+:)?" + Pattern.quote(attr)
                + "\\s*=\\s*\"([^\"]*)\"").matcher(m.group());
        return a.find() ? xmlUnescape(a.group(1).trim()) : "";
    }

    public static String extractAttrDeep(String xml, String tag, String attr) {
        String cur = xml;
        for (int i = 0; i < 4; i++) {
            String v = extractAttr(cur, tag, attr);
            if (!v.isEmpty()) return unescapeDeep(v);
            String next = xmlUnescape(cur);
            if (next.equals(cur)) break;
            cur = next;
        }
        return "";
    }

    /** 从 DIDL-Lite 元数据里取歌名/曲目标题。 */
    public static String didlTitle(String meta) {
        if (meta == null || meta.isEmpty()) return "";
        String plain = unescapeDeep(meta);
        String[] tags = {"dc:title", "title", "upnp:title", "media:title", "dc:creator", "upnp:artist"};
        for (String t : tags) {
            String v = extractTagDeep(plain, t);
            if (v.isEmpty()) continue;
            v = v.replaceAll("<[^>]*>", "").trim();
            if (!v.isEmpty() && !"unknown".equalsIgnoreCase(v)) return v;
        }
        return "";
    }

    /** 解析 UPnP/DIDL 时长："0:03:45"、"00:03:45.000"、"225" → 毫秒。 */
    public static long parseDurationMs(String s) {
        if (s == null) return 0;
        String v = s.trim();
        if (v.isEmpty() || "NOT_IMPLEMENTED".equalsIgnoreCase(v)) return 0;
        try {
            if (!v.contains(":")) return (long) (Double.parseDouble(v) * 1000);
            String[] p = v.split(":");
            double sec = 0;
            for (String x : p) sec = sec * 60 + Double.parseDouble(x);
            return (long) (sec * 1000);
        } catch (Exception e) { return 0; }
    }

    /** UPnP 时间格式 HH:MM:SS。 */
    public static String formatHms(long ms) {
        long t = Math.max(0, ms) / 1000;
        // upmpdcli 用 H:MM:SS（小时无前导零），DIDL 之外的响应一律对齐该格式
        return String.format(Locale.US, "%d:%02d:%02d", t / 3600, (t % 3600) / 60, t % 60);
    }

    /** 从 Content-Disposition 里取文件名。 */
    public static String contentDispositionName(String cd) {
        if (cd == null) return "";
        Matcher m = Pattern.compile("(?i)filename\\*?\\s*=\\s*(?:UTF-8''|\")?([^;\"]+)")
                .matcher(cd);
        if (!m.find()) return "";
        String s = m.group(1).trim();
        try { s = java.net.URLDecoder.decode(s, "UTF-8"); } catch (Exception ignored) {}
        return s;
    }

    /** 从 HTTP 头集合中取指定头（大小写不敏感）。 */
    public static String header(java.util.Map<String, String> headers, String key) {
        for (java.util.Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey().equalsIgnoreCase(key)) return e.getValue();
        }
        return "";
    }

    public static String sanitizeFileName(String s) {
        if (s == null || s.trim().isEmpty()) return "";
        String r = s.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]", "_").trim();
        r = r.replaceAll("\\s+", " ").trim();
        r = r.replaceAll("^[._ ]+", "");
        if (r.length() > 120) r = r.substring(0, 120);
        return r;
    }

    public static String guessExtension(String url, String contentType) {
        String path = url;
        int q = path.indexOf('?');
        if (q > 0) path = path.substring(0, q);
        int slash = path.lastIndexOf('/');
        String file = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = file.lastIndexOf('.');
        if (dot > 0 && dot < file.length() - 1) {
            String ext = file.substring(dot + 1);
            if (ext.matches("[A-Za-z0-9]{1,8}")) return ext.toLowerCase(Locale.US);
        }
        if (contentType != null) {
            String ct = contentType.toLowerCase(Locale.US).split(";")[0].trim();
            if (ct.equals("video/mp4")) return "mp4";
            if (ct.equals("video/x-matroska")) return "mkv";
            if (ct.equals("video/x-msvideo")) return "avi";
            if (ct.equals("audio/mpeg")) return "mp3";
            if (ct.equals("audio/mp4") || ct.equals("audio/aac")) return "m4a";
            if (ct.equals("audio/flac") || ct.equals("audio/x-flac")) return "flac";
            if (ct.equals("audio/ogg")) return "ogg";
            if (ct.equals("audio/wav") || ct.equals("audio/x-wav")) return "wav";
            if (ct.equals("image/jpeg")) return "jpg";
            if (ct.equals("image/png")) return "png";
            if (ct.equals("application/vnd.apple.mpegurl")) return "m3u8";
        }
        return "bin";
    }

    public static String mimeOf(String ext) {
        switch (ext) {
            case "mp4": case "m4v": return "video/mp4";
            case "mkv": return "video/x-matroska";
            case "ts": return "video/mp2t";
            case "avi": return "video/x-msvideo";
            case "mp3": return "audio/mpeg";
            case "m4a": case "aac": return "audio/aac";
            case "flac": return "audio/flac";
            case "ogg": return "audio/ogg";
            case "wav": return "audio/wav";
            case "jpg": case "jpeg": return "image/jpeg";
            case "png": return "image/png";
            case "m3u8": return "application/vnd.apple.mpegurl";
            default: return "application/octet-stream";
        }
    }

    public static String humanSize(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024 * 1024) return String.format(Locale.US, "%.1f KB", b / 1024f);
        if (b < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", b / (1024f * 1024));
        return String.format(Locale.US, "%.2f GB", b / (1024f * 1024 * 1024));
    }

    /** 把字节/秒格式化成下载速度，如「1.2 MB/s」。 */
    public static String humanSpeed(long bps) {
        if (bps <= 0) return "";
        if (bps < 1024) return bps + " B/s";
        if (bps < 1024 * 1024) return String.format(Locale.US, "%.1f KB/s", bps / 1024f);
        return String.format(Locale.US, "%.1f MB/s", bps / (1024f * 1024));
    }

    public static String httpDate() {
        return new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
                .format(new Date());
    }

    public static String timeStamp() {
        return new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());
    }
}
