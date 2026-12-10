package com.mjt.box.network.multiplexer;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Bộ phân tích và nhận diện giao thức (Zero-Dependency Protocol Sniffer).
 * Hỗ trợ kiểm tra cả gói tin từ Client (Request/Handshake) và phản hồi từ
 * Backend (Response/Banner).
 */
public class ProtocolSniffer {

    // Danh sách các HTTP Methods tiêu chuẩn
    private static final String[] HTTP_METHODS = {
            "GET ", "POST ", "HEAD ", "PUT ", "DELETE ", "OPTIONS ", "PATCH ", "CONNECT ", "TRACE "
    };

    /**
     * Thông tin chi tiết khi giải mã gói Handshake Minecraft Java
     */
    public static class MinecraftHandshakeInfo {
        public final int protocolVersion;
        public final String hostname;
        public final int nextState;
        public final boolean hasExtraPacketBytes;

        public MinecraftHandshakeInfo(int protocolVersion, String hostname, int nextState,
                boolean hasExtraPacketBytes) {
            this.protocolVersion = protocolVersion;
            this.hostname = hostname;
            this.nextState = nextState;
            this.hasExtraPacketBytes = hasExtraPacketBytes;
        }
    }

    /**
     * Nhận diện loại giao thức từ dữ liệu mồi của Client
     */
    public static ProtocolType detect(byte[] data, int length) {
        if (data == null || length <= 0) {
            return ProtocolType.UNKNOWN;
        }

        if (isHttp(data, length)) {
            return ProtocolType.HTTP;
        }

        if (isTls(data, length)) {
            return ProtocolType.HTTPS_TLS;
        }

        if (isSsh(data, length)) {
            return ProtocolType.SSH;
        }

        if (isMinecraft(data, length)) {
            return ProtocolType.MINECRAFT;
        }

        return ProtocolType.UNKNOWN;
    }

    // ==========================================
    // KIỂM TRA DỮ LIỆU CLIENT (INBOUND)
    // ==========================================

    public static boolean isHttp(byte[] data, int length) {
        if (length < 4)
            return false;
        String prefix = new String(data, 0, Math.min(length, 16), StandardCharsets.US_ASCII);
        for (String method : HTTP_METHODS) {
            if (prefix.startsWith(method)) {
                return true;
            }
        }
        return prefix.startsWith("PRI * HTTP/2");
    }

    /**
     * Kiểm tra xem dữ liệu HTTP đã chứa dấu kết thúc header (\r\n\r\n hoặc \n\n)
     * chưa
     */
    public static boolean isCompleteHttpHeader(byte[] data, int length) {
        if (data == null || length < 4)
            return false;
        String text = new String(data, 0, Math.min(length, 8192), StandardCharsets.ISO_8859_1);
        return text.contains("\r\n\r\n") || text.contains("\n\n");
    }

    public static boolean isTls(byte[] data, int length) {
        if (length < 3)
            return false;
        // 0x16 = TLS Handshake ClientHello, 0x03 = SSL 3.0 / TLS 1.x
        return (data[0] & 0xFF) == 0x16 && (data[1] & 0xFF) == 0x03;
    }

    public static boolean isSsh(byte[] data, int length) {
        if (length < 4)
            return false;
        String prefix = new String(data, 0, Math.min(length, 8), StandardCharsets.US_ASCII);
        return prefix.startsWith("SSH-");
    }

    public static boolean isMinecraft(byte[] data, int length) {
        if (length < 2)
            return false;
        if ((data[0] & 0xFF) == 0xFE) {
            return true;
        }
        return inspectMinecraftHandshake(data, length) != null;
    }

    /**
     * Phân tích đầy đủ gói Handshake Minecraft Java hiện đại.
     * Kiểm tra cấu trúc chặt chẽ để tránh nhận nhầm dữ liệu ngẫu nhiên.
     */
    public static MinecraftHandshakeInfo inspectMinecraftHandshake(byte[] data, int length) {
        try {
            int offset = 0;
            VarIntResult lenRes = readVarInt(data, offset, length);
            if (lenRes == null || lenRes.value < 5 || lenRes.value > 16384)
                return null;
            offset = lenRes.newOffset;
            int totalFirstPacketEnd = offset + lenRes.value;

            VarIntResult idRes = readVarInt(data, offset, length);
            if (idRes == null || idRes.value != 0x00)
                return null;
            offset = idRes.newOffset;

            VarIntResult protoRes = readVarInt(data, offset, length);
            if (protoRes == null || protoRes.value < 0)
                return null;
            offset = protoRes.newOffset;

            VarIntResult addrLenRes = readVarInt(data, offset, length);
            if (addrLenRes == null || addrLenRes.value < 1 || addrLenRes.value > 8192)
                return null;
            offset = addrLenRes.newOffset;

            String hostname = "";
            if (offset + addrLenRes.value <= length) {
                hostname = new String(data, offset, addrLenRes.value, StandardCharsets.UTF_8)
                        .split("\0")[0].toLowerCase(Locale.ROOT).trim();
                offset += addrLenRes.value;
            } else {
                return null;
            }

            // Đọc 2 byte port + 1 byte nextState nếu có đủ dữ liệu
            int nextState = 0;
            if (offset + 3 <= length) {
                offset += 2; // port unsigned short
                VarIntResult stateRes = readVarInt(data, offset, length);
                if (stateRes == null || stateRes.value < 1 || stateRes.value > 3) {
                    return null;
                }
                nextState = stateRes.value;
            }

            boolean hasExtra = length > totalFirstPacketEnd;
            return new MinecraftHandshakeInfo(protoRes.value, hostname, nextState, hasExtra);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Checks whether the buffer holds an incomplete Minecraft Java Handshake prefix
     * (e.g. BungeeCord IP-forwarding or Forge FML payloads split across TCP chunks).
     */
    public static boolean isIncompleteMinecraftHandshake(byte[] data, int length) {
        if (data == null || length <= 0 || length >= 16384) {
            return false;
        }
        if ((data[0] & 0xFF) == 0xFE) {
            return false;
        }
        VarIntResult lenRes = readVarInt(data, 0, length);
        if (lenRes == null) {
            return length < 3;
        }
        if (lenRes.value < 5 || lenRes.value > 16384) {
            return false;
        }
        int expectedEnd = lenRes.newOffset + lenRes.value;
        if (expectedEnd <= length) {
            return false;
        }
        VarIntResult idRes = readVarInt(data, lenRes.newOffset, length);
        if (idRes == null) {
            return lenRes.newOffset >= length;
        }
        if (idRes.value != 0x00) {
            return false;
        }
        VarIntResult protoRes = readVarInt(data, idRes.newOffset, length);
        if (protoRes == null) {
            return length - idRes.newOffset < 5;
        }
        if (protoRes.value < 0) {
            return false;
        }
        VarIntResult addrLenRes = readVarInt(data, protoRes.newOffset, length);
        if (addrLenRes == null) {
            return length - protoRes.newOffset < 5;
        }
        return addrLenRes.value >= 1 && addrLenRes.value <= 8192;
    }

    // ==========================================
    // XÁC MINH PHẢN HỒI TỪ BACKEND (OUTBOUND)
    // ==========================================

    /**
     * Xác minh phản hồi của backend có phải giao thức Shell (SSH/SFTP/FTP/Telnet)
     * hay không
     */
    public static boolean isShellResponse(byte[] data, int length) {
        if (isSshResponse(data, length) || isFtpResponse(data, length)) {
            return true;
        }
        // Telnet IAC negotiation (0xFF followed by WILL/WONT/DO/DONT)
        if (data != null && length >= 3 && (data[0] & 0xFF) == 0xFF) {
            int cmd = data[1] & 0xFF;
            return cmd >= 0xFB && cmd <= 0xFE;
        }
        return false;
    }

    public static boolean isSshResponse(byte[] data, int length) {
        if (data == null || length < 4) {
            return false;
        }
        String prefix = new String(data, 0, Math.min(length, 12), StandardCharsets.US_ASCII);
        return prefix.startsWith("SSH-");
    }

    public static boolean isFtpResponse(byte[] data, int length) {
        if (data == null || length < 4) {
            return false;
        }
        String prefix = new String(data, 0, Math.min(length, 12), StandardCharsets.US_ASCII);
        return prefix.startsWith("220 ") || prefix.startsWith("220-");
    }

    public static boolean isFtpClientHint(byte[] data, int length) {
        if (data == null || length < 4) {
            return false;
        }
        String prefix = new String(data, 0, Math.min(length, 12), StandardCharsets.US_ASCII)
                .toUpperCase(Locale.ROOT);
        return prefix.startsWith("USER ")
                || prefix.startsWith("AUTH ")
                || prefix.startsWith("FEAT")
                || prefix.startsWith("SYST")
                || prefix.startsWith("OPTS ")
                || prefix.startsWith("QUIT")
                || prefix.startsWith("HELP");
    }

    /**
     * Kiểm tra xem HTTP Request có phải tín hiệu NetherNet của Minecraft Bedrock
     * (MCPE) không
     */
    public static boolean isMcpeNetherNetRequest(byte[] data, int length) {
        if (!isHttp(data, length))
            return false;
        String path = extractHttpPath(data, length);
        return path != null && path.toLowerCase(Locale.ROOT).startsWith("/v1/join");
    }

    /**
     * Trích xuất mã trạng thái HTTP từ phản hồi backend (ví dụ "HTTP/1.1 200 OK" ->
     * 200).
     * Trả về -1 nếu không phải HTTP response hợp lệ.
     */
    public static int parseHttpStatusCode(byte[] data, int length) {
        if (data == null || length < 10)
            return -1;
        String head = new String(data, 0, Math.min(length, 64), StandardCharsets.US_ASCII);
        if (!head.startsWith("HTTP/"))
            return -1;
        int sp1 = head.indexOf(' ');
        if (sp1 < 0 || sp1 + 4 > head.length())
            return -1;
        int end = sp1 + 4;
        String codeStr = head.substring(sp1 + 1, end);
        try {
            return Integer.parseInt(codeStr);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Xác minh phản hồi HTTP là THÀNH CÔNG thực sự (1xx, 2xx, 3xx, 401, 403, HTML
     * thô, HTTP/2).
     * Các mã lỗi 400, 404, 405, 501, 502, 503 KHÔNG được coi là khớp chắc chắn ngay
     * lập tức.
     */
    public static boolean isHttpConfirmedSuccess(byte[] data, int length) {
        if (data == null || length < 5)
            return false;
        int status = parseHttpStatusCode(data, length);
        if (status > 0) {
            return (status >= 100 && status < 400) || status == 401 || status == 403;
        }
        String prefix = new String(data, 0, Math.min(length, 32), StandardCharsets.US_ASCII);
        if (prefix.startsWith("<!DOCTYPE") || prefix.startsWith("<!doctype")
                || prefix.startsWith("<html") || prefix.startsWith("<HTML")) {
            return true;
        }
        return length >= 9 && (data[3] & 0xFF) == 0x04 && data[4] == 0x00;
    }

    /**
     * Kiểm tra phản hồi HTTP có phải mã 404 / không hỗ trợ đường dẫn hay không
     * (cổng web sống nhưng không có route này)
     */
    public static boolean isHttpSoftNotFound(byte[] data, int length) {
        int status = parseHttpStatusCode(data, length);
        return status == 404 || status == 405 || status == 410 || status == 501;
    }

    /**
     * Kiểm tra xem phản hồi HTTP có chứa trang HTML hay không (dùng để tránh SPA
     * catch-all nuốt nhầm /v1/join)
     */
    public static boolean isHtmlHttpResponse(byte[] data, int length) {
        if (data == null || length < 5)
            return false;
        String sample = new String(data, 0, Math.min(length, 512), StandardCharsets.ISO_8859_1)
                .toLowerCase(Locale.ROOT);
        return sample.contains("content-type: text/html")
                || sample.contains("<!doctype html")
                || sample.contains("<html");
    }

    /**
     * Xác minh phản hồi của backend có phải HTTP Response (bất kỳ mã trạng thái)
     * hay không
     */
    public static boolean isHttpResponse(byte[] data, int length) {
        if (data == null || length < 5)
            return false;
        String prefix = new String(data, 0, Math.min(length, 32), StandardCharsets.US_ASCII);
        if (prefix.startsWith("HTTP/") || prefix.startsWith("<!DOCTYPE")
                || prefix.startsWith("<!doctype") || prefix.startsWith("<html")
                || prefix.startsWith("<HTML")) {
            return true;
        }
        // HTTP/2 SETTINGS frame (9+ bytes, type == 0x04)
        return length >= 9 && (data[3] & 0xFF) == 0x04 && data[4] == 0x00;
    }

    /**
     * Xác minh phản hồi của backend có phải TLS ServerHello / TLS Record hợp lệ hay
     * không
     */
    public static boolean isTlsResponse(byte[] data, int length) {
        if (data == null || length < 3)
            return false;
        int recordType = data[0] & 0xFF;
        int majorVer = data[1] & 0xFF;
        // 0x16=Handshake, 0x15=Alert, 0x14=ChangeCipherSpec, Major=0x03
        return majorVer == 0x03 && (recordType == 0x16 || recordType == 0x15 || recordType == 0x14);
    }

    // ==========================================
    // TRÍCH XUẤT METADATA (HOSTNAME / PATH)
    // ==========================================

    public static String extractMinecraftHostname(byte[] data, int length) {
        MinecraftHandshakeInfo info = inspectMinecraftHandshake(data, length);
        return info != null ? info.hostname : null;
    }

    public static String extractHttpHost(byte[] data, int length) {
        try {
            String text = new String(data, 0, Math.min(length, 2048), StandardCharsets.US_ASCII);
            String[] lines = text.split("\r?\n");
            for (String line : lines) {
                if (line.toLowerCase(Locale.ROOT).startsWith("host:")) {
                    String hostVal = line.substring(5).trim();
                    if (hostVal.contains(":")) {
                        hostVal = hostVal.substring(0, hostVal.indexOf(':'));
                    }
                    return hostVal.toLowerCase(Locale.ROOT).trim();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static String extractHttpPath(byte[] data, int length) {
        try {
            String text = new String(data, 0, Math.min(length, 2048), StandardCharsets.US_ASCII);
            int firstLineEnd = text.indexOf("\r\n");
            if (firstLineEnd == -1)
                firstLineEnd = text.indexOf('\n');
            if (firstLineEnd > 0) {
                String firstLine = text.substring(0, firstLineEnd);
                String[] parts = firstLine.split(" ");
                if (parts.length >= 2) {
                    return parts[1];
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static boolean isWebSocketUpgrade(byte[] data, int length) {
        if (data == null || length < 16) {
            return false;
        }
        String text = new String(data, 0, Math.min(length, 4096), StandardCharsets.ISO_8859_1)
                .toLowerCase(Locale.ROOT);
        int headerEnd = text.indexOf("\r\n\r\n");
        if (headerEnd < 0) {
            headerEnd = text.indexOf("\n\n");
        }
        String head = headerEnd > 0 ? text.substring(0, headerEnd) : text;
        for (String line : head.split("\r?\n")) {
            if (line.trim().startsWith("upgrade:") && line.toLowerCase(Locale.ROOT).contains("websocket")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Viết lại URI mục tiêu của HTTP request (giữ nguyên phần body nhị phân phía sau),
     * chèn X-Forwarded-Prefix và đặt Connection: close nếu không phải WebSocket Upgrade.
     */
    public static byte[] rewriteHttpRequest(byte[] data, String newTargetUri, String forwardedPrefix,
                                            boolean forceConnectionClose) {
        if (data == null || data.length < 4) {
            return data;
        }
        int[] endInfo = findHttpHeaderEnd(data);
        if (endInfo == null) {
            return data;
        }
        int headerEnd = endInfo[0];
        String headerText = new String(data, 0, headerEnd, StandardCharsets.ISO_8859_1);
        String eol = headerText.contains("\r\n") ? "\r\n" : "\n";
        String[] lines = headerText.split("\r?\n", -1);
        if (lines.length == 0) {
            return data;
        }

        StringBuilder rebuilt = new StringBuilder(headerEnd + 96);
        String reqLine = lines[0];
        if (newTargetUri != null && !newTargetUri.isEmpty()) {
            int sp1 = reqLine.indexOf(' ');
            int sp2 = sp1 >= 0 ? reqLine.indexOf(' ', sp1 + 1) : -1;
            if (sp1 >= 0 && sp2 > sp1) {
                rebuilt.append(reqLine, 0, sp1 + 1)
                        .append(newTargetUri)
                        .append(reqLine.substring(sp2));
            } else {
                rebuilt.append(reqLine);
            }
        } else {
            rebuilt.append(reqLine);
        }

        boolean hasForwardedPrefix = false;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty() && i == lines.length - 1) {
                continue;
            }
            String lower = line.toLowerCase(Locale.ROOT);
            if (forceConnectionClose && lower.startsWith("connection:")) {
                if (!lower.contains("upgrade")) {
                    continue;
                }
            }
            if (lower.startsWith("x-forwarded-prefix:")) {
                hasForwardedPrefix = true;
            }
            rebuilt.append(eol).append(line);
        }

        if (!hasForwardedPrefix && forwardedPrefix != null && !forwardedPrefix.isEmpty()) {
            rebuilt.append(eol).append("X-Forwarded-Prefix: ").append(forwardedPrefix);
        }
        if (forceConnectionClose) {
            rebuilt.append(eol).append("Connection: close");
        }

        byte[] newHeaderBytes = rebuilt.toString().getBytes(StandardCharsets.ISO_8859_1);
        int bodyOffset = headerEnd; // giữ nguyên cả \r\n\r\n + body gốc phía sau
        int remaining = data.length - bodyOffset;
        byte[] result = new byte[newHeaderBytes.length + remaining];
        System.arraycopy(newHeaderBytes, 0, result, 0, newHeaderBytes.length);
        System.arraycopy(data, bodyOffset, result, newHeaderBytes.length, remaining);
        return result;
    }

    /**
     * Viết lại header phản hồi HTTP (chèn lại tiền tố dịch vụ vào Location chuyển hướng nội bộ
     * và đặt Connection: close nếu không phải 101 Switching Protocols).
     */
    public static byte[] rewriteHttpResponse(byte[] data, String servicePrefix, boolean forceConnectionClose) {
        if (data == null || data.length < 10) {
            return data;
        }
        String checkPrefix = new String(data, 0, Math.min(data.length, 5), StandardCharsets.US_ASCII);
        if (!"HTTP/".equals(checkPrefix)) {
            return data;
        }
        int status = parseHttpStatusCode(data, data.length);
        if (status == 101) {
            return data;
        }
        int[] endInfo = findHttpHeaderEnd(data);
        if (endInfo == null) {
            return data;
        }
        int headerEnd = endInfo[0];
        String headerText = new String(data, 0, headerEnd, StandardCharsets.ISO_8859_1);
        String eol = headerText.contains("\r\n") ? "\r\n" : "\n";
        String[] lines = headerText.split("\r?\n", -1);
        if (lines.length == 0) {
            return data;
        }

        String normPrefix = null;
        if (servicePrefix != null && !servicePrefix.trim().isEmpty()) {
            normPrefix = servicePrefix.trim();
            if (!normPrefix.startsWith("/")) {
                normPrefix = "/" + normPrefix;
            }
            if (normPrefix.length() > 1 && normPrefix.endsWith("/")) {
                normPrefix = normPrefix.substring(0, normPrefix.length() - 1);
            }
        }

        StringBuilder rebuilt = new StringBuilder(headerEnd + 64);
        rebuilt.append(lines[0]);
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty() && i == lines.length - 1) {
                continue;
            }
            String lower = line.toLowerCase(Locale.ROOT);
            if (forceConnectionClose && lower.startsWith("connection:")) {
                continue;
            }
            if (normPrefix != null && lower.startsWith("location:")) {
                String loc = line.substring(9).trim();
                if (loc.startsWith("/") && !loc.startsWith("//")) {
                    String lowerLoc = loc.toLowerCase(Locale.ROOT);
                    String lowerPref = normPrefix.toLowerCase(Locale.ROOT);
                    if (!lowerLoc.equals(lowerPref) && !lowerLoc.startsWith(lowerPref + "/")) {
                        line = "Location: " + normPrefix + loc;
                    }
                }
            }
            rebuilt.append(eol).append(line);
        }
        if (forceConnectionClose) {
            rebuilt.append(eol).append("Connection: close");
        }

        byte[] newHeaderBytes = rebuilt.toString().getBytes(StandardCharsets.ISO_8859_1);
        int remaining = data.length - headerEnd;
        byte[] result = new byte[newHeaderBytes.length + remaining];
        System.arraycopy(newHeaderBytes, 0, result, 0, newHeaderBytes.length);
        System.arraycopy(data, headerEnd, result, newHeaderBytes.length, remaining);
        return result;
    }

    private static int[] findHttpHeaderEnd(byte[] data) {
        for (int i = 0; i < data.length - 1; i++) {
            if (i + 3 < data.length
                    && data[i] == '\r' && data[i + 1] == '\n'
                    && data[i + 2] == '\r' && data[i + 3] == '\n') {
                return new int[]{i, 4};
            }
            if (data[i] == '\n' && data[i + 1] == '\n') {
                return new int[]{i, 2};
            }
        }
        return null;
    }

    private static VarIntResult readVarInt(byte[] data, int offset, int maxLen) {
        int value = 0;
        int bitOffset = 0;
        for (int i = 0; i < 5; i++) {
            if (offset + i >= maxLen)
                return null;
            int b = data[offset + i] & 0xFF;
            value |= (b & 0x7F) << bitOffset;
            if ((b & 0x80) == 0) {
                return new VarIntResult(value, offset + i + 1);
            }
            bitOffset += 7;
        }
        return null;
    }

    private static class VarIntResult {
        final int value;
        final int newOffset;

        VarIntResult(int value, int newOffset) {
            this.value = value;
            this.newOffset = newOffset;
        }
    }
}
