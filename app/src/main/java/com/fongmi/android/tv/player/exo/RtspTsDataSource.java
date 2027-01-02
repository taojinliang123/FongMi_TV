package com.fongmi.android.tv.player.exo;

import android.net.Uri;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.datasource.BaseDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 电信 PLTV 等 RTSP 源的 RTP/MP2T（payload type 33）直通数据源。
 *
 * Media3 官方 RtspMediaSource 只支持 H264/AAC/AC3 等基本流，不支持 PT33 的
 * MPEG-TS 封装（androidx/media#1426），电信 PLTV 的 SDP 正是 MP2T，所以 EXO
 * 握手后拿不到轨道、一直转圈，而 FFmpeg/IJK 能秒播。这里自己完成
 * OPTIONS/DESCRIBE/SETUP/PLAY 握手，剥掉 RTP 头后把 TS 字节喂给
 * ProgressiveMediaSource 的 TsExtractor，EXO 即可直接播。
 *
 * 传输方式跟随 RtspTransport：默认 RTP over TCP（interleaved），
 * 失败切 UDP 后走 UDP 收包。只用于 /PLTV/ 地址，其余 RTSP 仍走官方源。
 */
final class RtspTsDataSource extends BaseDataSource {

    private static final String TAG = "RtspTsDataSource";
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 15_000;
    private static final int MAX_REDIRECTS = 3;

    static final class Factory implements DataSource.Factory {
        private final boolean useTcp;
        @Nullable
        private final String userAgent;

        Factory(boolean useTcp, @Nullable String userAgent) {
            this.useTcp = useTcp;
            this.userAgent = userAgent;
        }

        @Override
        public DataSource createDataSource() {
            return new RtspTsDataSource(useTcp, userAgent);
        }
    }

    private final boolean useTcp;
    @Nullable
    private final String userAgent;

    @Nullable
    private Uri uri;
    @Nullable
    private Socket socket;
    @Nullable
    private InputStream input;
    @Nullable
    private OutputStream output;
    @Nullable
    private DatagramSocket udpSocket;
    @Nullable
    private String sessionId;
    @Nullable
    private String playUrl;
    private int cseq;
    private int rtpChannel;
    private volatile boolean closed;
    @Nullable
    private Thread keepAlive;

    // 当前 RTP 包剥头后的 TS 载荷
    private byte[] payload = new byte[0];
    private int payloadPos;
    private int payloadLen;

    private RtspTsDataSource(boolean useTcp, @Nullable String userAgent) {
        super(true);
        this.useTcp = useTcp;
        this.userAgent = userAgent;
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        uri = dataSpec.uri;
        closed = false;
        transferInitializing(dataSpec);
        try {
            handshake(uri.toString());
        } catch (IOException e) {
            closeQuietly();
            throw e;
        }
        transferStarted(dataSpec);
        return C.LENGTH_UNSET;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) return 0;
        while (payloadPos >= payloadLen) {
            if (!fillPayload()) return C.RESULT_END_OF_INPUT;
        }
        int count = Math.min(length, payloadLen - payloadPos);
        System.arraycopy(payload, payloadPos, buffer, offset, count);
        payloadPos += count;
        bytesTransferred(count);
        return count;
    }

    @Nullable
    @Override
    public Uri getUri() {
        return uri;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        // TEARDOWN 尽力而为，不等响应，避免关播放器卡住
        try {
            if (output != null && sessionId != null && playUrl != null) {
                writeRequest("TEARDOWN", playUrl, Map.of("Session", sessionId));
            }
        } catch (Exception ignored) {
        }
        closeQuietly();
        transferEnded();
    }

    private void closeQuietly() {
        if (keepAlive != null) keepAlive.interrupt();
        keepAlive = null;
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {
        }
        if (udpSocket != null) udpSocket.close();
        socket = null;
        input = null;
        output = null;
        udpSocket = null;
        sessionId = null;
        payload = new byte[0];
        payloadPos = payloadLen = 0;
    }

    // ---- RTSP 握手 ----

    private void handshake(String url) throws IOException {
        String current = url;
        for (int redirect = 0; ; redirect++) {
            connect(current);
            // OPTIONS 只探活：PLTV 服务器的 Public 头不一定列 DESCRIBE，
            // 官方 Media3 会因此报 DESCRIBE not supported；这里不看 Public，直接 DESCRIBE
            try {
                request("OPTIONS", current, Map.of());
            } catch (IOException ignored) {
                // OPTIONS 失败不阻断，后面 DESCRIBE 才是判定
                connect(current);
            }
            Response describe = request("DESCRIBE", current, Map.of("Accept", "application/sdp"));
            if (isRedirect(describe.status) && describe.headers.containsKey("location")) {
                if (redirect >= MAX_REDIRECTS) throw new IOException("RTSP too many redirects");
                current = describe.headers.get("location");
                Log.i(TAG, "DESCRIBE redirect to " + current);
                closeQuietly();
                continue;
            }
            if (describe.status != 200) throw new IOException("RTSP DESCRIBE failed: " + describe.status);
            String sdp = new String(describe.body, StandardCharsets.UTF_8);
            String base = describe.headers.getOrDefault("content-base", current);
            String control = parseControl(sdp);
            String setupUrl = resolveControl(base, control);
            Log.i(TAG, "SDP control=" + control + " setup=" + setupUrl + " tcp=" + useTcp);

            Map<String, String> setupHeaders = new LinkedHashMap<>();
            if (useTcp) {
                setupHeaders.put("Transport", "RTP/AVP/TCP;unicast;interleaved=0-1");
            } else {
                udpSocket = new DatagramSocket();
                udpSocket.setSoTimeout(READ_TIMEOUT_MS);
                int port = udpSocket.getLocalPort();
                setupHeaders.put("Transport", "RTP/AVP;unicast;client_port=" + port + "-" + (port + 1));
            }
            Response setup = request("SETUP", setupUrl, setupHeaders);
            if (setup.status != 200) throw new IOException("RTSP SETUP failed: " + setup.status);
            sessionId = parseSession(setup.headers.get("session"));
            rtpChannel = parseInterleaved(setup.headers.get("transport"));

            playUrl = base;
            Map<String, String> playHeaders = new LinkedHashMap<>();
            if (sessionId != null) playHeaders.put("Session", sessionId);
            playHeaders.put("Range", "npt=0.000-");
            Response play = request("PLAY", playUrl, playHeaders);
            if (play.status != 200) throw new IOException("RTSP PLAY failed: " + play.status);
            Log.i(TAG, "PLAY ok session=" + sessionId + " channel=" + rtpChannel);
            startKeepAlive();
            return;
        }
    }

    private void connect(String url) throws IOException {
        closeQuietly();
        Uri parsed = Uri.parse(url);
        String host = parsed.getHost();
        if (host == null) throw new IOException("RTSP no host: " + url);
        int port = parsed.getPort() > 0 ? parsed.getPort() : 554;
        socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
        socket.setSoTimeout(READ_TIMEOUT_MS);
        socket.setTcpNoDelay(true);
        input = new BufferedInputStream(socket.getInputStream(), 64 * 1024);
        output = socket.getOutputStream();
        cseq = 0;
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    /** 从 SDP 里找 MP2T（PT33）媒体段的 control；找不到退回第一个媒体段 */
    @Nullable
    private static String parseControl(String sdp) {
        String firstControl = null;
        String sectionControl = null;
        boolean sectionMp2t = false;
        for (String raw : sdp.split("\r\n|\n")) {
            String line = raw.trim();
            if (line.startsWith("m=")) {
                if (sectionMp2t && sectionControl != null) return sectionControl;
                sectionControl = null;
                // m=video 0 RTP/AVP 33
                String[] parts = line.substring(2).split("\\s+");
                sectionMp2t = parts.length >= 4 && "33".equals(parts[3]);
            } else if (line.startsWith("a=rtpmap:") && line.toUpperCase(Locale.ROOT).contains("MP2T")) {
                sectionMp2t = true;
            } else if (line.startsWith("a=control:")) {
                String control = line.substring("a=control:".length()).trim();
                if (!"*".equals(control)) {
                    sectionControl = control;
                    if (firstControl == null) firstControl = control;
                }
            }
        }
        if (sectionMp2t && sectionControl != null) return sectionControl;
        return firstControl;
    }

    private static String resolveControl(String base, @Nullable String control) {
        if (control == null || control.isEmpty() || "*".equals(control)) return base;
        if (control.toLowerCase(Locale.ROOT).startsWith("rtsp://")
                || control.toLowerCase(Locale.ROOT).startsWith("rtsps://")) return control;
        return base.endsWith("/") ? base + control : base + "/" + control;
    }

    @Nullable
    private static String parseSession(@Nullable String header) {
        if (header == null) return null;
        String id = header.split(";", 2)[0].trim();
        return id.isEmpty() ? null : id;
    }

    private static int parseInterleaved(@Nullable String transport) {
        if (transport != null) {
            for (String part : transport.split(";")) {
                String trimmed = part.trim().toLowerCase(Locale.ROOT);
                if (trimmed.startsWith("interleaved=")) {
                    try {
                        return Integer.parseInt(trimmed.substring("interleaved=".length()).split("-", 2)[0]);
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        return 0;
    }

    private void startKeepAlive() {
        keepAlive = new Thread(() -> {
            while (!closed && !Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(30_000);
                } catch (InterruptedException e) {
                    return;
                }
                if (closed || output == null || playUrl == null) return;
                try {
                    Map<String, String> headers = sessionId == null ? Map.of() : Map.of("Session", sessionId);
                    writeRequest("OPTIONS", playUrl, headers);
                } catch (Exception e) {
                    return;
                }
            }
        }, "rtsp-ts-keepalive");
        keepAlive.setDaemon(true);
        keepAlive.start();
    }

    // ---- RTSP 报文读写 ----

    private static final class Response {
        int status;
        final Map<String, String> headers = new LinkedHashMap<>();
        byte[] body = new byte[0];
    }

    private Response request(String method, String url, Map<String, String> headers) throws IOException {
        writeRequest(method, url, headers);
        return readResponse();
    }

    private synchronized void writeRequest(String method, String url, Map<String, String> headers) throws IOException {
        if (output == null) throw new IOException("RTSP not connected");
        StringBuilder builder = new StringBuilder();
        builder.append(method).append(' ').append(url).append(" RTSP/1.0\r\n");
        builder.append("CSeq: ").append(++cseq).append("\r\n");
        builder.append("User-Agent: ").append(userAgent != null ? userAgent : "Lavf60.3.100").append("\r\n");
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            builder.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
        }
        builder.append("\r\n");
        output.write(builder.toString().getBytes(StandardCharsets.UTF_8));
        output.flush();
    }

    private Response readResponse() throws IOException {
        // 跳过可能的 interleaved 帧与服务器主动请求，只认 RTSP/ 响应
        while (true) {
            String statusLine = readLine();
            if (statusLine == null) throw new EOFException("RTSP connection closed");
            if (!statusLine.startsWith("RTSP/")) continue;
            Response response = new Response();
            String[] parts = statusLine.split("\\s+", 3);
            response.status = parts.length >= 2 ? parseInt(parts[1]) : 0;
            String line;
            while ((line = readLine()) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    response.headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                            line.substring(colon + 1).trim());
                }
            }
            int length = parseInt(response.headers.getOrDefault("content-length", "0"));
            if (length > 0) response.body = readFully(length);
            return response;
        }
    }

    @Nullable
    private String readLine() throws IOException {
        if (input == null) throw new IOException("RTSP not connected");
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int b;
        boolean any = false;
        while ((b = input.read()) != -1) {
            any = true;
            if (b == '\n') break;
            if (b != '\r') line.write(b);
        }
        if (!any) return null;
        return line.toString(StandardCharsets.UTF_8.name());
    }

    private byte[] readFully(int length) throws IOException {
        byte[] data = new byte[length];
        int read = 0;
        while (read < length) {
            int count = input.read(data, read, length - read);
            if (count == -1) throw new EOFException("RTSP body truncated");
            read += count;
        }
        return data;
    }

    private static int parseInt(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    // ---- RTP 载荷 ----

    /** 读下一个 RTP 包并剥头，载荷放进 payload；连接结束返回 false */
    private boolean fillPayload() throws IOException {
        if (useTcp) return fillPayloadTcp();
        return fillPayloadUdp();
    }

    private boolean fillPayloadTcp() throws IOException {
        while (true) {
            int first = input.read();
            if (first == -1) return false;
            if (first == '$') {
                int channel = input.read();
                int hi = input.read();
                int lo = input.read();
                if ((channel | hi | lo) == -1) return false;
                int length = (hi << 8) | lo;
                byte[] packet = readFully(length);
                if (channel != rtpChannel) continue; // RTCP 等其它通道丢弃
                if (stripRtp(packet, length)) return true;
            } else {
                // RTSP 文本（保活响应等）：把这一行读完，响应头一并跳过
                skipTextMessage(first);
            }
        }
    }

    private void skipTextMessage(int first) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        line.write(first);
        int b;
        while ((b = input.read()) != -1 && b != '\n') {
            if (b != '\r') line.write(b);
        }
        // 继续读头直到空行
        int contentLength = 0;
        String header;
        while ((header = readLine()) != null && !header.isEmpty()) {
            if (header.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                contentLength = parseInt(header.substring(header.indexOf(':') + 1));
            }
        }
        if (contentLength > 0) readFully(contentLength);
    }

    private boolean fillPayloadUdp() throws IOException {
        byte[] packet = new byte[64 * 1024];
        while (true) {
            DatagramPacket datagram = new DatagramPacket(packet, packet.length);
            udpSocket.receive(datagram);
            if (stripRtp(packet, datagram.getLength())) return true;
        }
    }

    /** 剥 RTP 头（含 CSRC/扩展/填充），剩余即 TS 字节 */
    private boolean stripRtp(byte[] packet, int length) {
        if (length < 12) return false;
        int version = (packet[0] >> 6) & 0x3;
        if (version != 2) return false;
        boolean padding = (packet[0] & 0x20) != 0;
        boolean extension = (packet[0] & 0x10) != 0;
        int csrcCount = packet[0] & 0x0F;
        int headerLength = 12 + csrcCount * 4;
        if (extension) {
            if (length < headerLength + 4) return false;
            int extWords = ((packet[headerLength + 2] & 0xFF) << 8) | (packet[headerLength + 3] & 0xFF);
            headerLength += 4 + extWords * 4;
        }
        int end = length;
        if (padding && end > headerLength) end -= packet[end - 1] & 0xFF;
        if (end <= headerLength) return false;
        payload = packet;
        payloadPos = headerLength;
        payloadLen = end;
        return true;
    }
}
