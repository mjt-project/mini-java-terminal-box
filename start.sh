#!/bin/sh
# ==============================================================================
# MJT Box Standalone Launcher
# Tự động tìm mjt-box-release-<version>.jar (hoặc mjt-box_<version>.jar) và phát hiện Java phù hợp môi trường
# (Termux / Alpine / Docker / Linux thuần).
# ==============================================================================
set -e

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$SCRIPT_DIR"

JAR_FILE=""
for candidate in "$SCRIPT_DIR"/mjt-box_*.jar "$SCRIPT_DIR"/mjt-box-*.jar "$SCRIPT_DIR"/target/mjt-box_*.jar "$SCRIPT_DIR"/target/mjt-box-*.jar; do
    if [ -f "$candidate" ]; then
        JAR_FILE="$candidate"
    fi
done

if [ -z "$JAR_FILE" ]; then
    echo "[!] Không tìm thấy file mjt-box-release-<version>.jar (hãy chạy 'mvn package -DskipTests' trước)." >&2
    exit 1
fi

is_termux() {
    [ -n "${TERMUX_VERSION:-}" ] || [ -d /data/data/com.termux/files/usr ] || case "${PREFIX:-}" in *com.termux*) true ;; *) false ;; esac
}

find_java() {
    if [ -x "$SCRIPT_DIR/.mjt-box/jre/bin/java" ]; then
        echo "$SCRIPT_DIR/.mjt-box/jre/bin/java"
        return 0
    fi
    if [ -x "$SCRIPT_DIR/.mjt/jre/bin/java" ]; then
        echo "$SCRIPT_DIR/.mjt/jre/bin/java"
        return 0
    fi
    if [ -x "$SCRIPT_DIR/.mjt-jre/bin/java" ]; then
        echo "$SCRIPT_DIR/.mjt-jre/bin/java"
        return 0
    fi
    if command -v java >/dev/null 2>&1; then
        command -v java
        return 0
    fi
    return 1
}

bootstrap_portable_jre() {
    if is_termux; then
        if command -v pkg >/dev/null 2>&1; then
            echo "[*] Phát hiện môi trường Android/Termux. Đang cài đặt OpenJDK 21 bản Termux..."
            pkg install -y openjdk-21 || pkg install -y openjdk-17
            if command -v java >/dev/null 2>&1; then
                return 0
            fi
        fi
        echo "[-] Không thể cài OpenJDK trên Termux (hãy chạy thủ công: pkg update && pkg install openjdk-21)." >&2
        exit 1
    fi

    if [ -f /etc/alpine-release ] && command -v apk >/dev/null 2>&1; then
        echo "[*] Phát hiện Alpine Linux. Đang thử cài openjdk21-jre qua apk..."
        if apk add --no-cache openjdk21-jre || apk add --no-cache openjdk17-jre; then
            return 0
        fi
    fi

    UNAME_ARCH="$(uname -m)"
    case "$UNAME_ARCH" in
        x86_64|amd64) JRE_ARCH="x64" ;;
        aarch64|arm64) JRE_ARCH="aarch64" ;;
        armv7*|armv8l|armhf|arm) JRE_ARCH="arm" ;;
        i*86|x86) JRE_ARCH="x86" ;;
        *)
            echo "[-] Kiến trúc CPU '$UNAME_ARCH' chưa hỗ trợ tự tải JRE." >&2
            exit 1
            ;;
    esac

    OS_LIBC="linux"
    if [ -f /etc/alpine-release ]; then
        OS_LIBC="alpine-linux"
    fi

    JRE_URL="https://api.adoptium.net/v3/binary/latest/21/ga/${OS_LIBC}/${JRE_ARCH}/jre/hotspot/normal/eclipse"
    JRE_DIR="$SCRIPT_DIR/.mjt-box/jre"
    JRE_TMP="$SCRIPT_DIR/.mjt-box/jre-tmp.tar.gz"
    mkdir -p "$SCRIPT_DIR/.mjt-box"

    echo "[*] Hệ thống chưa có sẵn Java. Đang tải Temurin JRE 21 (${OS_LIBC}/${JRE_ARCH})..."
    if command -v curl >/dev/null 2>&1; then
        curl -fL "$JRE_URL" -o "$JRE_TMP"
    elif command -v wget >/dev/null 2>&1; then
        wget -O "$JRE_TMP" "$JRE_URL"
    else
        echo "[-] Thiếu cả 'curl' lẫn 'wget' để tự tải JRE." >&2
        exit 1
    fi

    rm -rf "$JRE_DIR"
    mkdir -p "$JRE_DIR"
    tar -xzf "$JRE_TMP" -C "$JRE_DIR" --strip-components=1
    rm -f "$JRE_TMP"
    chmod +x "$JRE_DIR/bin/java"
    echo "[+] Đã cài đặt Portable JRE tại $JRE_DIR"
}

JAVA_BIN="$(find_java || true)"
if [ -z "$JAVA_BIN" ]; then
    bootstrap_portable_jre
    JAVA_BIN="$(find_java || true)"
fi

if [ -z "$JAVA_BIN" ]; then
    echo "[-] Không tìm thấy trình thực thi 'java' sau khi cài đặt." >&2
    exit 1
fi

exec "$JAVA_BIN" -jar "$JAR_FILE" "$@"
