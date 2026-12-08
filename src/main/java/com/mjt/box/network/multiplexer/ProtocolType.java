package com.mjt.box.network.multiplexer;

import com.mjt.box.i18n.I18n;

/**
 * Các loại giao thức được hỗ trợ nhận diện tự động trên cùng một cổng.
 */
public enum ProtocolType {
    MINECRAFT("Minecraft Protocol"),
    HTTP("HTTP / WebSocket"),
    HTTPS_TLS("HTTPS / TLS"),
    SSH("SSH Protocol"),
    UNKNOWN("Không xác định (Fallback)");

    private final String description;

    ProtocolType(String description) {
        this.description = description;
    }

    public String getDescription() {
        if (this == UNKNOWN) {
            return I18n.t("proto.unknown");
        }
        return description;
    }
}
