package com.example.dlnasaver;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Random;

/** SSDP 发现：加入组播、应答 M-SEARCH、广播 alive/byebye。 */
public class Ssdp implements Runnable {

    private static final String GROUP = "239.255.255.250";
    private static final int PORT = 1900;
    private static final String SERVER = "Linux/5.10 UPnP/1.1 DLNADOC/1.50 DLNASaver/1.3";

    private final ReceiverState state;
    private final Random random = new Random();
    private volatile boolean running = true;
    private MulticastSocket socket;

    private String[] targets() {
        return new String[]{
                "upnp:rootdevice",
                state.udn,
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "urn:schemas-upnp-org:service:AVTransport:1",
                "urn:schemas-upnp-org:service:ConnectionManager:1",
                "urn:schemas-upnp-org:service:RenderingControl:1"
        };
    }

    public Ssdp(ReceiverState state) { this.state = state; }

    public void stop() {
        running = false;
        try { notifyAll("ssdp:byebye"); } catch (Exception ignored) {}
        if (socket != null) {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    @Override
    public void run() {
        try {
            socket = new MulticastSocket(null);
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(PORT));
            socket.joinGroup(InetAddress.getByName(GROUP));
            socket.setTimeToLive(4);
            socket.setSoTimeout(2000);
            state.log("SSDP 已启动 (UDP 1900, 组播 " + GROUP + ")");
            for (int i = 0; i < 5; i++) {
                notifyAll("ssdp:alive");
                try { Thread.sleep(500); } catch (InterruptedException e) { break; }
            }
            byte[] buf = new byte[4096];
            long lastAlive = System.currentTimeMillis();
            while (running) {
                // 周期 alive 必须在每轮循环开头检查：局域网组播繁忙时 receive() 几乎不会
                // 触发 SocketTimeoutException，只在超时分支里判断会导致 alive 永不发送、
                // 控制点缓存过期后设备从列表消失。
                if (System.currentTimeMillis() - lastAlive >= 10000) {
                    notifyAll("ssdp:alive");
                    lastAlive = System.currentTimeMillis();
                }
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    socket.receive(p);
                } catch (SocketTimeoutException e) {
                    continue;
                } catch (IOException e) {
                    if (running) state.log("SSDP 接收异常: " + e.getMessage());
                    break;
                }
                String msg = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                if (!msg.regionMatches(true, 0, "M-SEARCH", 0, 8)) continue;
                if (!msg.toLowerCase().contains("ssdp:discover")) continue;
                String st = headerOf(msg, "ST");
                if (st.isEmpty()) st = "ssdp:all";
                int mx = 1;
                try { mx = Integer.parseInt(headerOf(msg, "MX")); } catch (Exception ignored) {}
                final int delay = random.nextInt(Math.max(1, Math.min(mx, 3)) * 200);
                try { Thread.sleep(delay); } catch (InterruptedException ignored) {}
                respond(p.getAddress(), p.getPort(), st);
            }
        } catch (Exception e) {
            state.log("SSDP 启动失败: " + e);
        } finally {
            state.log("SSDP 已停止");
        }
    }

    private void respond(InetAddress addr, int port, String st) {
        String ip = Util.getLocalIpv4();
        String location = "http://" + ip + ":" + state.httpPort + "/description.xml";
        String[] list;
        if ("ssdp:all".equalsIgnoreCase(st)) list = targets();
        else if (isKnown(st)) list = new String[]{st};
        else return;
        for (String nt : list) {
            String usn = usn(nt);
            String resp = "HTTP/1.1 200 OK\r\n"
                    + "CACHE-CONTROL: max-age=90\r\n"
                    + "DATE: " + Util.httpDate() + "\r\n"
                    + "EXT:\r\n"
                    + "LOCATION: " + location + "\r\n"
                    + "SERVER: " + SERVER + "\r\n"
                    + "ST: " + nt + "\r\n"
                    + "USN: " + usn + "\r\n"
                    + "BOOTID.UPNP.ORG: " + state.bootId + "\r\n"
                    + "CONFIGID.UPNP.ORG: 1\r\n"
                    + "X-DLNADOC: DMR-1.50\r\n"
                    + "Content-Length: 0\r\n\r\n";
            send(resp.getBytes(StandardCharsets.UTF_8), addr, port);
        }
        state.log("应答 M-SEARCH: " + st + " <- " + addr.getHostAddress());
    }

    private void notifyAll(String nts) {
        String ip = Util.getLocalIpv4();
        String location = "http://" + ip + ":" + state.httpPort + "/description.xml";
        InetAddress group;
        try { group = InetAddress.getByName(GROUP); } catch (Exception e) { return; }
        for (String nt : targets()) {
            String notify = "NOTIFY * HTTP/1.1\r\n"
                    + "HOST: " + GROUP + ":" + PORT + "\r\n"
                    + "CACHE-CONTROL: max-age=90\r\n"
                    + ("ssdp:alive".equals(nts) ? "LOCATION: " + location + "\r\n" : "")
                    + "SERVER: " + SERVER + "\r\n"
                    + "NT: " + nt + "\r\n"
                    + "NTS: " + nts + "\r\n"
                    + "USN: " + usn(nt) + "\r\n"
                    + "BOOTID.UPNP.ORG: " + state.bootId + "\r\n"
                    + "CONFIGID.UPNP.ORG: 1\r\n"
                    + "X-DLNADOC: DMR-1.50\r\n\r\n";
            send(notify.getBytes(StandardCharsets.UTF_8), group, PORT);
        }
    }

    private void send(byte[] data, InetAddress addr, int port) {
        MulticastSocket s = socket;
        if (s == null || s.isClosed()) return;
        try { s.send(new DatagramPacket(data, data.length, addr, port)); }
        catch (IOException e) { state.log("SSDP 发送失败: " + e.getMessage()); }
    }

    private boolean isKnown(String st) {
        for (String t : targets()) if (t.equalsIgnoreCase(st)) return true;
        return false;
    }

    private String usn(String nt) {
        if (nt.equals(state.udn) || "upnp:rootdevice".equals(nt)) {
            return "upnp:rootdevice".equals(nt) ? state.udn + "::upnp:rootdevice" : state.udn;
        }
        return state.udn + "::" + nt;
    }

    private static String headerOf(String msg, String key) {
        for (String line : msg.split("\\r?\\n")) {
            int c = line.indexOf(':');
            if (c > 0 && line.substring(0, c).trim().equalsIgnoreCase(key)) {
                return line.substring(c + 1).trim();
            }
        }
        return "";
    }
}
