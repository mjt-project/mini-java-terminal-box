package com.mjt.box.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Detailed daemon configuration holders backed by {@code config/service/}:
 * <ul>
 *     <li>{@link AccountDirectoryConfig} -&gt; {@code config/service/account.conf}</li>
 *     <li>{@link SshdDaemonConfig}       -&gt; {@code config/service/sshd.conf}</li>
 *     <li>{@link SftpDaemonConfig}       -&gt; {@code config/service/sftp.conf}</li>
 *     <li>{@link FtpDaemonConfig}        -&gt; {@code config/service/ftp.conf}</li>
 * </ul>
 */
public final class DaemonConfigs {

    private DaemonConfigs() {
    }

    public static final class SshdDaemonConfig {
        private final String ip;
        private final String portRaw;
        private final boolean smartMultiplexerRoute;

        private final String allowTcpForwarding;
        private final String permitOpen;
        private final String gatewayPorts;
        private final boolean allowAgentForwarding;
        private final boolean allowX11Forwarding;
        private final String x11BindHost;
        private final int x11DisplayOffset;
        private final int x11MaxDisplays;

        private final boolean passwordAuthentication;
        private final boolean pubkeyAuthentication;
        private final String authorizedKeysFile;
        private final String preferredAuthentications;
        private final int maxAuthTries;
        private final int loginGraceTimeSec;

        private final boolean permitTty;
        private final boolean permitExec;
        private final String shellModeOverride;
        private final String hostnameOverride;
        private final String promptSymbolOverride;
        private final int maxSessionsOverride;
        private final int maxConcurrentChannels;

        private final int clientAliveIntervalSec;
        private final int clientAliveCountMax;
        private final int idleTimeoutSec;
        private final int channelOpenTimeoutSec;
        private final int commandExitTimeoutSec;

        private final boolean tcpNoDelay;
        private final boolean socketKeepAlive;
        private final int nioWorkers;
        private final long windowSize;
        private final long maxPacketSize;
        private final int forwarderBufferSize;

        private final String hostKeyAlgorithm;
        private final int hostKeySize;
        private final String hostKeyFile;
        private final String serverIdentification;
        private final String welcomeBanner;
        private final boolean showShellBanner;

        public SshdDaemonConfig(
                String ip, String portRaw, boolean smartMultiplexerRoute,
                String allowTcpForwarding, String permitOpen, String gatewayPorts,
                boolean allowAgentForwarding, boolean allowX11Forwarding,
                String x11BindHost, int x11DisplayOffset, int x11MaxDisplays,
                boolean passwordAuthentication, boolean pubkeyAuthentication,
                String authorizedKeysFile, String preferredAuthentications,
                int maxAuthTries, int loginGraceTimeSec,
                boolean permitTty, boolean permitExec,
                String shellModeOverride, String hostnameOverride, String promptSymbolOverride,
                int maxSessionsOverride, int maxConcurrentChannels,
                int clientAliveIntervalSec, int clientAliveCountMax,
                int idleTimeoutSec, int channelOpenTimeoutSec, int commandExitTimeoutSec,
                boolean tcpNoDelay, boolean socketKeepAlive, int nioWorkers,
                long windowSize, long maxPacketSize, int forwarderBufferSize,
                String hostKeyAlgorithm, int hostKeySize, String hostKeyFile,
                String serverIdentification, String welcomeBanner, boolean showShellBanner) {
            this.ip = normalizeBindIp(ip);
            this.portRaw = normalizePortRaw(portRaw);
            this.smartMultiplexerRoute = smartMultiplexerRoute;
            this.allowTcpForwarding = normalizeTcpForwardingMode(allowTcpForwarding);
            this.permitOpen = (permitOpen == null || permitOpen.trim().isEmpty()) ? "any" : permitOpen.trim();
            this.gatewayPorts = normalizeGatewayPorts(gatewayPorts);
            this.allowAgentForwarding = allowAgentForwarding;
            this.allowX11Forwarding = allowX11Forwarding;
            this.x11BindHost = (x11BindHost == null || x11BindHost.trim().isEmpty()) ? "127.0.0.1" : x11BindHost.trim();
            this.x11DisplayOffset = Math.max(0, x11DisplayOffset);
            this.x11MaxDisplays = Math.max(1, x11MaxDisplays);
            this.passwordAuthentication = passwordAuthentication;
            this.pubkeyAuthentication = pubkeyAuthentication;
            this.authorizedKeysFile = authorizedKeysFile != null ? authorizedKeysFile.trim() : "";
            this.preferredAuthentications = preferredAuthentications != null ? preferredAuthentications.trim() : "";
            this.maxAuthTries = Math.max(1, maxAuthTries);
            this.loginGraceTimeSec = Math.max(0, loginGraceTimeSec);
            this.permitTty = permitTty;
            this.permitExec = permitExec;
            this.shellModeOverride = shellModeOverride != null ? shellModeOverride.trim().toLowerCase(Locale.ROOT) : "";
            this.hostnameOverride = hostnameOverride != null ? hostnameOverride.trim() : "";
            this.promptSymbolOverride = promptSymbolOverride != null ? promptSymbolOverride.trim() : "";
            this.maxSessionsOverride = Math.max(0, maxSessionsOverride);
            this.maxConcurrentChannels = Math.max(0, maxConcurrentChannels);
            this.clientAliveIntervalSec = Math.max(0, clientAliveIntervalSec);
            this.clientAliveCountMax = Math.max(1, clientAliveCountMax);
            this.idleTimeoutSec = Math.max(0, idleTimeoutSec);
            this.channelOpenTimeoutSec = Math.max(1, channelOpenTimeoutSec);
            this.commandExitTimeoutSec = Math.max(1, commandExitTimeoutSec);
            this.tcpNoDelay = tcpNoDelay;
            this.socketKeepAlive = socketKeepAlive;
            this.nioWorkers = Math.max(0, nioWorkers);
            this.windowSize = Math.max(65536L, windowSize);
            this.maxPacketSize = Math.max(4096L, maxPacketSize);
            this.forwarderBufferSize = Math.max(4096, forwarderBufferSize);
            this.hostKeyAlgorithm = normalizeHostKeyAlgo(hostKeyAlgorithm);
            this.hostKeySize = Math.max(0, hostKeySize);
            this.hostKeyFile = (hostKeyFile == null || hostKeyFile.trim().isEmpty())
                    ? "config/.keys/ssh_host_key.ser"
                    : hostKeyFile.trim();
            this.serverIdentification = serverIdentification != null ? serverIdentification.trim() : "";
            this.welcomeBanner = welcomeBanner != null ? welcomeBanner : "";
            this.showShellBanner = showShellBanner;
        }

        public static SshdDaemonConfig defaults() {
            return new SshdDaemonConfig(
                    "127.0.0.1", "auto", true,
                    "all", "any", "no",
                    true, true,
                    "127.0.0.1", 10, 100,
                    true, true,
                    "", "publickey,password,keyboard-interactive",
                    6, 300,
                    true, true,
                    "", "", "",
                    0, 0,
                    30, 3,
                    1800, 30, 5,
                    true, true, 0,
                    2097152L, 32768L, 32768,
                    "RSA", 2048, "config/.keys/ssh_host_key.ser",
                    "", "", true
            );
        }

        private static String normalizeTcpForwardingMode(String raw) {
            if (raw == null || raw.trim().isEmpty()) {
                return "all";
            }
            String low = raw.trim().toLowerCase(Locale.ROOT);
            if ("yes".equals(low) || "true".equals(low) || "all".equals(low) || "on".equals(low)) {
                return "all";
            }
            if ("no".equals(low) || "false".equals(low) || "none".equals(low) || "off".equals(low)) {
                return "no";
            }
            if ("local".equals(low) || "direct".equals(low)) {
                return "local";
            }
            if ("remote".equals(low) || "reverse".equals(low)) {
                return "remote";
            }
            return "all";
        }

        private static String normalizeGatewayPorts(String raw) {
            if (raw == null || raw.trim().isEmpty()) {
                return "no";
            }
            String low = raw.trim().toLowerCase(Locale.ROOT);
            if ("yes".equals(low) || "true".equals(low)) {
                return "yes";
            }
            if ("clientspecified".equals(low) || "client".equals(low)) {
                return "clientspecified";
            }
            return "no";
        }

        private static String normalizeHostKeyAlgo(String raw) {
            if (raw == null || raw.trim().isEmpty()) {
                return "RSA";
            }
            String up = raw.trim().toUpperCase(Locale.ROOT);
            if ("ECDSA".equals(up) || "EC".equals(up)) {
                return "EC";
            }
            if ("ED25519".equals(up) || "EDDSA".equals(up)) {
                return "EdDSA";
            }
            if ("DSA".equals(up)) {
                return "DSA";
            }
            return "RSA";
        }

        public String getIp() { return ip; }
        public String getPortRaw() { return portRaw; }
        public boolean isSmartMultiplexerRoute() { return smartMultiplexerRoute; }

        public String getAllowTcpForwarding() { return allowTcpForwarding; }
        public String getPermitOpen() { return permitOpen; }
        public String getGatewayPorts() { return gatewayPorts; }
        public boolean isAllowAgentForwarding() { return allowAgentForwarding; }
        public boolean isAllowX11Forwarding() { return allowX11Forwarding; }
        public String getX11BindHost() { return x11BindHost; }
        public int getX11DisplayOffset() { return x11DisplayOffset; }
        public int getX11MaxDisplays() { return x11MaxDisplays; }

        public boolean isPasswordAuthentication() { return passwordAuthentication; }
        public boolean isPubkeyAuthentication() { return pubkeyAuthentication; }
        public String getAuthorizedKeysFile() { return authorizedKeysFile; }
        public String getPreferredAuthentications() { return preferredAuthentications; }
        public int getMaxAuthTries() { return maxAuthTries; }
        public int getLoginGraceTimeSec() { return loginGraceTimeSec; }

        public boolean isPermitTty() { return permitTty; }
        public boolean isPermitExec() { return permitExec; }
        public String getShellModeOverride() { return shellModeOverride; }
        public String getHostnameOverride() { return hostnameOverride; }
        public String getPromptSymbolOverride() { return promptSymbolOverride; }
        public int getMaxSessionsOverride() { return maxSessionsOverride; }
        public int getMaxConcurrentChannels() { return maxConcurrentChannels; }

        public int getClientAliveIntervalSec() { return clientAliveIntervalSec; }
        public int getClientAliveCountMax() { return clientAliveCountMax; }
        public int getIdleTimeoutSec() { return idleTimeoutSec; }
        public int getChannelOpenTimeoutSec() { return channelOpenTimeoutSec; }
        public int getCommandExitTimeoutSec() { return commandExitTimeoutSec; }

        public boolean isTcpNoDelay() { return tcpNoDelay; }
        public boolean isSocketKeepAlive() { return socketKeepAlive; }
        public int getNioWorkers() { return nioWorkers; }
        public long getWindowSize() { return windowSize; }
        public long getMaxPacketSize() { return maxPacketSize; }
        public int getForwarderBufferSize() { return forwarderBufferSize; }

        public String getHostKeyAlgorithm() { return hostKeyAlgorithm; }
        public int getHostKeySize() { return hostKeySize; }
        public String getHostKeyFile() { return hostKeyFile; }
        public String getServerIdentification() { return serverIdentification; }
        public String getWelcomeBanner() { return welcomeBanner; }
        public boolean isShowShellBanner() { return showShellBanner; }

        public boolean allowsLocalTcpForwarding() {
            return "all".equals(allowTcpForwarding) || "local".equals(allowTcpForwarding);
        }

        public boolean allowsRemoteTcpForwarding() {
            return "all".equals(allowTcpForwarding) || "remote".equals(allowTcpForwarding);
        }

        public boolean isPermitOpenAllowed(String host, int port) {
            if ("none".equalsIgnoreCase(permitOpen)) {
                return false;
            }
            if ("any".equalsIgnoreCase(permitOpen) || "*".equals(permitOpen) || "*:*".equals(permitOpen)) {
                return true;
            }
            String normHost = host != null ? host.trim().toLowerCase(Locale.ROOT) : "";
            String[] rules = permitOpen.split("[,\\s]+");
            for (String rawRule : rules) {
                if (rawRule == null || rawRule.trim().isEmpty()) {
                    continue;
                }
                String rule = rawRule.trim().toLowerCase(Locale.ROOT);
                if ("any".equals(rule) || "*".equals(rule) || "*:*".equals(rule)) {
                    return true;
                }
                if ("none".equals(rule)) {
                    return false;
                }
                int lastColon = rule.lastIndexOf(':');
                if (lastColon <= 0) {
                    if (hostMatches(rule, normHost)) {
                        return true;
                    }
                    continue;
                }
                String ruleHost = stripIpv6Brackets(rule.substring(0, lastColon));
                String rulePort = rule.substring(lastColon + 1);
                if (hostMatches(ruleHost, stripIpv6Brackets(normHost)) && portMatches(rulePort, port)) {
                    return true;
                }
            }
            return false;
        }

        public boolean isListenBindAllowed(String bindHost) {
            if (!allowsRemoteTcpForwarding()) {
                return false;
            }
            if ("yes".equals(gatewayPorts) || "clientspecified".equals(gatewayPorts)) {
                return true;
            }
            if (bindHost == null || bindHost.trim().isEmpty()) {
                return true;
            }
            String h = stripIpv6Brackets(bindHost.trim().toLowerCase(Locale.ROOT));
            return isLoopbackHost(h);
        }

        private static String stripIpv6Brackets(String host) {
            if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
                return host.substring(1, host.length() - 1);
            }
            return host;
        }

        private static boolean hostMatches(String ruleHost, String targetHost) {
            if ("*".equals(ruleHost) || ruleHost.isEmpty()) {
                return true;
            }
            if (ruleHost.equals(targetHost)) {
                return true;
            }
            return isLoopbackHost(ruleHost) && isLoopbackHost(targetHost);
        }

        private static boolean isLoopbackHost(String h) {
            return "127.0.0.1".equals(h) || "localhost".equals(h)
                    || "::1".equals(h) || "0:0:0:0:0:0:0:1".equals(h);
        }

        private static boolean portMatches(String rulePort, int targetPort) {
            if ("*".equals(rulePort) || "any".equals(rulePort)) {
                return true;
            }
            try {
                return Integer.parseInt(rulePort) == targetPort;
            } catch (NumberFormatException e) {
                return false;
            }
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof SshdDaemonConfig)) return false;
            SshdDaemonConfig that = (SshdDaemonConfig) o;
            return smartMultiplexerRoute == that.smartMultiplexerRoute
                    && allowAgentForwarding == that.allowAgentForwarding
                    && allowX11Forwarding == that.allowX11Forwarding
                    && x11DisplayOffset == that.x11DisplayOffset
                    && x11MaxDisplays == that.x11MaxDisplays
                    && passwordAuthentication == that.passwordAuthentication
                    && pubkeyAuthentication == that.pubkeyAuthentication
                    && maxAuthTries == that.maxAuthTries
                    && loginGraceTimeSec == that.loginGraceTimeSec
                    && permitTty == that.permitTty
                    && permitExec == that.permitExec
                    && maxSessionsOverride == that.maxSessionsOverride
                    && maxConcurrentChannels == that.maxConcurrentChannels
                    && clientAliveIntervalSec == that.clientAliveIntervalSec
                    && clientAliveCountMax == that.clientAliveCountMax
                    && idleTimeoutSec == that.idleTimeoutSec
                    && channelOpenTimeoutSec == that.channelOpenTimeoutSec
                    && commandExitTimeoutSec == that.commandExitTimeoutSec
                    && tcpNoDelay == that.tcpNoDelay
                    && socketKeepAlive == that.socketKeepAlive
                    && nioWorkers == that.nioWorkers
                    && windowSize == that.windowSize
                    && maxPacketSize == that.maxPacketSize
                    && forwarderBufferSize == that.forwarderBufferSize
                    && hostKeySize == that.hostKeySize
                    && showShellBanner == that.showShellBanner
                    && Objects.equals(ip, that.ip)
                    && Objects.equals(portRaw, that.portRaw)
                    && Objects.equals(allowTcpForwarding, that.allowTcpForwarding)
                    && Objects.equals(permitOpen, that.permitOpen)
                    && Objects.equals(gatewayPorts, that.gatewayPorts)
                    && Objects.equals(x11BindHost, that.x11BindHost)
                    && Objects.equals(authorizedKeysFile, that.authorizedKeysFile)
                    && Objects.equals(preferredAuthentications, that.preferredAuthentications)
                    && Objects.equals(shellModeOverride, that.shellModeOverride)
                    && Objects.equals(hostnameOverride, that.hostnameOverride)
                    && Objects.equals(promptSymbolOverride, that.promptSymbolOverride)
                    && Objects.equals(hostKeyAlgorithm, that.hostKeyAlgorithm)
                    && Objects.equals(hostKeyFile, that.hostKeyFile)
                    && Objects.equals(serverIdentification, that.serverIdentification)
                    && Objects.equals(welcomeBanner, that.welcomeBanner);
        }

        @Override
        public int hashCode() {
            return Objects.hash(ip, portRaw, smartMultiplexerRoute,
                    allowTcpForwarding, permitOpen, gatewayPorts, allowAgentForwarding,
                    allowX11Forwarding, x11BindHost, x11DisplayOffset, x11MaxDisplays,
                    passwordAuthentication, pubkeyAuthentication, authorizedKeysFile, preferredAuthentications,
                    maxAuthTries, loginGraceTimeSec, permitTty, permitExec,
                    shellModeOverride, hostnameOverride, promptSymbolOverride, maxSessionsOverride,
                    maxConcurrentChannels, clientAliveIntervalSec, clientAliveCountMax, idleTimeoutSec,
                    channelOpenTimeoutSec, commandExitTimeoutSec, tcpNoDelay, socketKeepAlive,
                    nioWorkers, windowSize, maxPacketSize, forwarderBufferSize,
                    hostKeyAlgorithm, hostKeySize, hostKeyFile, serverIdentification,
                    welcomeBanner, showShellBanner);
        }
    }

    public static final class SftpDaemonConfig {
        private final String ip;
        private final String portRaw;
        private final boolean smartMultiplexerRoute;

        private final int sftpVersion;
        private final boolean autoFollowLinks;
        private final int maxOpenHandlesPerSession;
        private final int maxReadDataPacketLength;
        private final int maxWriteDataPacketLength;
        private final int readBufferSize;
        private final int writeBufferSize;
        private final int writeChunkSize;
        private final int copyBufSize;
        private final int maxReaddirDataSize;
        private final int poolSize;
        private final String nameDecodingCharset;
        private final String rootDirOverride;
        private final Boolean readOnlyOverride;
        private final int maxSessionsOverride;
        private final String authorizedKeysFileOverride;

        public SftpDaemonConfig(
                String ip, String portRaw, boolean smartMultiplexerRoute,
                int sftpVersion, boolean autoFollowLinks, int maxOpenHandlesPerSession,
                int maxReadDataPacketLength, int maxWriteDataPacketLength,
                int readBufferSize, int writeBufferSize, int writeChunkSize,
                int copyBufSize, int maxReaddirDataSize, int poolSize,
                String nameDecodingCharset, String rootDirOverride, Boolean readOnlyOverride,
                int maxSessionsOverride, String authorizedKeysFileOverride) {
            this.ip = normalizeBindIp(ip);
            this.portRaw = normalizePortRaw(portRaw);
            this.smartMultiplexerRoute = smartMultiplexerRoute;
            this.sftpVersion = (sftpVersion >= 3 && sftpVersion <= 6) ? sftpVersion : 0;
            this.autoFollowLinks = autoFollowLinks;
            this.maxOpenHandlesPerSession = Math.max(1, maxOpenHandlesPerSession);
            this.maxReadDataPacketLength = Math.max(4096, maxReadDataPacketLength);
            this.maxWriteDataPacketLength = Math.max(4096, maxWriteDataPacketLength);
            this.readBufferSize = Math.max(4096, readBufferSize);
            this.writeBufferSize = Math.max(4096, writeBufferSize);
            this.writeChunkSize = Math.max(4096, writeChunkSize);
            this.copyBufSize = Math.max(4096, copyBufSize);
            this.maxReaddirDataSize = Math.max(4096, maxReaddirDataSize);
            this.poolSize = Math.max(0, poolSize);
            this.nameDecodingCharset = (nameDecodingCharset == null || nameDecodingCharset.trim().isEmpty())
                    ? "UTF-8" : nameDecodingCharset.trim();
            this.rootDirOverride = rootDirOverride != null ? rootDirOverride.trim() : "";
            this.readOnlyOverride = readOnlyOverride;
            this.maxSessionsOverride = Math.max(0, maxSessionsOverride);
            this.authorizedKeysFileOverride = authorizedKeysFileOverride != null ? authorizedKeysFileOverride.trim() : "";
        }

        public static SftpDaemonConfig defaults() {
            return new SftpDaemonConfig(
                    "127.0.0.1", "auto", true,
                    0, true, 64,
                    65536, 65536,
                    32768, 32768, 32768,
                    32768, 16384, 0,
                    "UTF-8", "", null,
                    0, ""
            );
        }

        public String getIp() { return ip; }
        public String getPortRaw() { return portRaw; }
        public boolean isSmartMultiplexerRoute() { return smartMultiplexerRoute; }

        public int getSftpVersion() { return sftpVersion; }
        public boolean isAutoFollowLinks() { return autoFollowLinks; }
        public int getMaxOpenHandlesPerSession() { return maxOpenHandlesPerSession; }
        public int getMaxReadDataPacketLength() { return maxReadDataPacketLength; }
        public int getMaxWriteDataPacketLength() { return maxWriteDataPacketLength; }
        public int getReadBufferSize() { return readBufferSize; }
        public int getWriteBufferSize() { return writeBufferSize; }
        public int getWriteChunkSize() { return writeChunkSize; }
        public int getCopyBufSize() { return copyBufSize; }
        public int getMaxReaddirDataSize() { return maxReaddirDataSize; }
        public int getPoolSize() { return poolSize; }
        public String getNameDecodingCharset() { return nameDecodingCharset; }
        public String getRootDirOverride() { return rootDirOverride; }
        public Boolean getReadOnlyOverride() { return readOnlyOverride; }
        public int getMaxSessionsOverride() { return maxSessionsOverride; }
        public String getAuthorizedKeysFileOverride() { return authorizedKeysFileOverride; }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof SftpDaemonConfig)) return false;
            SftpDaemonConfig that = (SftpDaemonConfig) o;
            return smartMultiplexerRoute == that.smartMultiplexerRoute
                    && sftpVersion == that.sftpVersion
                    && autoFollowLinks == that.autoFollowLinks
                    && maxOpenHandlesPerSession == that.maxOpenHandlesPerSession
                    && maxReadDataPacketLength == that.maxReadDataPacketLength
                    && maxWriteDataPacketLength == that.maxWriteDataPacketLength
                    && readBufferSize == that.readBufferSize
                    && writeBufferSize == that.writeBufferSize
                    && writeChunkSize == that.writeChunkSize
                    && copyBufSize == that.copyBufSize
                    && maxReaddirDataSize == that.maxReaddirDataSize
                    && poolSize == that.poolSize
                    && maxSessionsOverride == that.maxSessionsOverride
                    && Objects.equals(ip, that.ip)
                    && Objects.equals(portRaw, that.portRaw)
                    && Objects.equals(nameDecodingCharset, that.nameDecodingCharset)
                    && Objects.equals(rootDirOverride, that.rootDirOverride)
                    && Objects.equals(readOnlyOverride, that.readOnlyOverride)
                    && Objects.equals(authorizedKeysFileOverride, that.authorizedKeysFileOverride);
        }

        @Override
        public int hashCode() {
            return Objects.hash(ip, portRaw, smartMultiplexerRoute,
                    sftpVersion, autoFollowLinks, maxOpenHandlesPerSession,
                    maxReadDataPacketLength, maxWriteDataPacketLength,
                    readBufferSize, writeBufferSize, writeChunkSize, copyBufSize,
                    maxReaddirDataSize, poolSize, nameDecodingCharset,
                    rootDirOverride, readOnlyOverride, maxSessionsOverride, authorizedKeysFileOverride);
        }
    }

    public static final class FtpDaemonConfig {
        private final String ip;
        private final String portRaw;
        private final boolean smartMultiplexerRoute;
        private final int maxSessions;

        private final int maxLogins;
        private final int maxThreads;
        private final int maxLoginFailures;
        private final int loginFailureDelayMs;
        private final int maxAnonymousLogins;
        private final int idleTimeoutSec;
        private final int dataIdleTimeoutSec;
        private final boolean activeEnabled;
        private final boolean passiveIpCheck;
        private final String passivePortsOverride;
        private final String passiveExternalAddressOverride;
        private final Boolean allowAnonymousOverride;
        private final String rootDirOverride;
        private final Boolean readOnlyOverride;

        public FtpDaemonConfig(
                String ip, String portRaw, boolean smartMultiplexerRoute, int maxSessions,
                int maxLogins, int maxThreads, int maxLoginFailures, int loginFailureDelayMs,
                int maxAnonymousLogins, int idleTimeoutSec, int dataIdleTimeoutSec,
                boolean activeEnabled, boolean passiveIpCheck,
                String passivePortsOverride, String passiveExternalAddressOverride,
                Boolean allowAnonymousOverride, String rootDirOverride, Boolean readOnlyOverride) {
            this.ip = normalizeBindIp(ip);
            this.portRaw = normalizePortRaw(portRaw);
            this.smartMultiplexerRoute = smartMultiplexerRoute;
            this.maxSessions = Math.max(0, maxSessions);
            this.maxLogins = Math.max(0, maxLogins);
            this.maxThreads = Math.max(1, maxThreads);
            this.maxLoginFailures = Math.max(1, maxLoginFailures);
            this.loginFailureDelayMs = Math.max(0, loginFailureDelayMs);
            this.maxAnonymousLogins = Math.max(0, maxAnonymousLogins);
            this.idleTimeoutSec = Math.max(0, idleTimeoutSec);
            this.dataIdleTimeoutSec = Math.max(0, dataIdleTimeoutSec);
            this.activeEnabled = activeEnabled;
            this.passiveIpCheck = passiveIpCheck;
            this.passivePortsOverride = passivePortsOverride != null ? passivePortsOverride.trim() : "";
            this.passiveExternalAddressOverride = passiveExternalAddressOverride != null
                    ? passiveExternalAddressOverride.trim() : "";
            this.allowAnonymousOverride = allowAnonymousOverride;
            this.rootDirOverride = rootDirOverride != null ? rootDirOverride.trim() : "";
            this.readOnlyOverride = readOnlyOverride;
        }

        public static FtpDaemonConfig defaults() {
            return new FtpDaemonConfig(
                    "127.0.0.1", "auto", true, 0,
                    100, 64, 10, 200,
                    20, 300, 300,
                    true, false,
                    "auto", "", Boolean.FALSE, "", null
            );
        }

        public String getIp() { return ip; }
        public String getPortRaw() { return portRaw; }
        public boolean isSmartMultiplexerRoute() { return smartMultiplexerRoute; }
        public int getMaxSessions() { return maxSessions; }

        public int getMaxLogins() { return maxLogins; }
        public int getMaxThreads() { return maxThreads; }
        public int getMaxLoginFailures() { return maxLoginFailures; }
        public int getLoginFailureDelayMs() { return loginFailureDelayMs; }
        public int getMaxAnonymousLogins() { return maxAnonymousLogins; }
        public int getIdleTimeoutSec() { return idleTimeoutSec; }
        public int getDataIdleTimeoutSec() { return dataIdleTimeoutSec; }
        public boolean isActiveEnabled() { return activeEnabled; }
        public boolean isPassiveIpCheck() { return passiveIpCheck; }
        public String getPassivePortsOverride() { return passivePortsOverride; }
        public String getPassiveExternalAddressOverride() { return passiveExternalAddressOverride; }
        public Boolean getAllowAnonymousOverride() { return allowAnonymousOverride; }
        public String getRootDirOverride() { return rootDirOverride; }
        public Boolean getReadOnlyOverride() { return readOnlyOverride; }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof FtpDaemonConfig)) return false;
            FtpDaemonConfig that = (FtpDaemonConfig) o;
            return smartMultiplexerRoute == that.smartMultiplexerRoute
                    && maxSessions == that.maxSessions
                    && maxLogins == that.maxLogins
                    && maxThreads == that.maxThreads
                    && maxLoginFailures == that.maxLoginFailures
                    && loginFailureDelayMs == that.loginFailureDelayMs
                    && maxAnonymousLogins == that.maxAnonymousLogins
                    && idleTimeoutSec == that.idleTimeoutSec
                    && dataIdleTimeoutSec == that.dataIdleTimeoutSec
                    && activeEnabled == that.activeEnabled
                    && passiveIpCheck == that.passiveIpCheck
                    && Objects.equals(ip, that.ip)
                    && Objects.equals(portRaw, that.portRaw)
                    && Objects.equals(passivePortsOverride, that.passivePortsOverride)
                    && Objects.equals(passiveExternalAddressOverride, that.passiveExternalAddressOverride)
                    && Objects.equals(allowAnonymousOverride, that.allowAnonymousOverride)
                    && Objects.equals(rootDirOverride, that.rootDirOverride)
                    && Objects.equals(readOnlyOverride, that.readOnlyOverride);
        }

        @Override
        public int hashCode() {
            return Objects.hash(ip, portRaw, smartMultiplexerRoute, maxSessions,
                    maxLogins, maxThreads, maxLoginFailures, loginFailureDelayMs,
                    maxAnonymousLogins, idleTimeoutSec, dataIdleTimeoutSec,
                    activeEnabled, passiveIpCheck, passivePortsOverride,
                    passiveExternalAddressOverride, allowAnonymousOverride,
                    rootDirOverride, readOnlyOverride);
        }
    }

    /**
     * Single user account entry defined in {@code config/service/account.conf}.
     */
    public static final class AccountEntry {
        private final String username;
        private final String password;
        private final boolean allowSsh;
        private final boolean allowSftp;
        private final boolean allowFtp;
        private final boolean readOnly;
        private final String rootDir;
        private final String authorizedKeysFile;
        private final String shellMode;

        public AccountEntry(
                String username, String password,
                boolean allowSsh, boolean allowSftp, boolean allowFtp,
                boolean readOnly, String rootDir, String authorizedKeysFile, String shellMode) {
            this.username = username != null ? username.trim() : "";
            this.password = password != null ? password : "";
            this.allowSsh = allowSsh;
            this.allowSftp = allowSftp;
            this.allowFtp = allowFtp;
            this.readOnly = readOnly;
            String normRoot = rootDir != null ? rootDir.trim() : "";
            this.rootDir = normRoot.isEmpty() ? "auto" : normRoot;
            this.authorizedKeysFile = authorizedKeysFile != null ? authorizedKeysFile.trim() : "";
            String normShell = shellMode != null ? shellMode.trim().toLowerCase(Locale.ROOT) : "";
            this.shellMode = normShell.isEmpty() ? "auto" : normShell;
        }

        public String getUsername() { return username; }
        public String getPassword() { return password; }
        public boolean isAllowSsh() { return allowSsh; }
        public boolean isAllowSftp() { return allowSftp; }
        public boolean isAllowFtp() { return allowFtp; }
        public boolean isReadOnly() { return readOnly; }
        public String getRootDir() { return rootDir; }
        public String getAuthorizedKeysFile() { return authorizedKeysFile; }
        public String getShellMode() { return shellMode; }

        public boolean hasValidPasswordCredentials() {
            return !username.isEmpty() && !password.isEmpty();
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof AccountEntry)) return false;
            AccountEntry that = (AccountEntry) o;
            return allowSsh == that.allowSsh
                    && allowSftp == that.allowSftp
                    && allowFtp == that.allowFtp
                    && readOnly == that.readOnly
                    && Objects.equals(username, that.username)
                    && Objects.equals(password, that.password)
                    && Objects.equals(rootDir, that.rootDir)
                    && Objects.equals(authorizedKeysFile, that.authorizedKeysFile)
                    && Objects.equals(shellMode, that.shellMode);
        }

        @Override
        public int hashCode() {
            return Objects.hash(username, password, allowSsh, allowSftp, allowFtp,
                    readOnly, rootDir, authorizedKeysFile, shellMode);
        }
    }

    /**
     * Global service switches ({@code ssh=true}, {@code sftp=true}, {@code ftp=false})
     * and user accounts loaded from {@code config/service/account.conf}.
     */
    public static final class AccountDirectoryConfig {
        private final boolean sshEnabled;
        private final boolean sftpEnabled;
        private final boolean ftpEnabled;
        private final List<AccountEntry> accounts;

        public AccountDirectoryConfig(
                boolean sshEnabled, boolean sftpEnabled, boolean ftpEnabled,
                List<AccountEntry> accounts) {
            this.sshEnabled = sshEnabled;
            this.sftpEnabled = sftpEnabled;
            this.ftpEnabled = ftpEnabled;
            this.accounts = accounts != null
                    ? Collections.unmodifiableList(new ArrayList<>(accounts))
                    : Collections.emptyList();
        }

        public boolean isSshEnabled() { return sshEnabled; }
        public boolean isSftpEnabled() { return sftpEnabled; }
        public boolean isFtpEnabled() { return ftpEnabled; }
        public List<AccountEntry> getAccounts() { return accounts; }

        public AccountEntry getPrimaryAccount() {
            return accounts.isEmpty() ? null : accounts.get(0);
        }

        public AccountEntry findByUsername(String username) {
            if (username == null) {
                return null;
            }
            for (AccountEntry acc : accounts) {
                if (acc.getUsername().equals(username)) {
                    return acc;
                }
            }
            return null;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof AccountDirectoryConfig)) return false;
            AccountDirectoryConfig that = (AccountDirectoryConfig) o;
            return sshEnabled == that.sshEnabled
                    && sftpEnabled == that.sftpEnabled
                    && ftpEnabled == that.ftpEnabled
                    && Objects.equals(accounts, that.accounts);
        }

        @Override
        public int hashCode() {
            return Objects.hash(sshEnabled, sftpEnabled, ftpEnabled, accounts);
        }
    }

    private static String normalizeBindIp(String raw) {
        if (raw == null || raw.trim().isEmpty() || "auto".equalsIgnoreCase(raw.trim())) {
            return "127.0.0.1";
        }
        return raw.trim();
    }

    private static String normalizePortRaw(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "auto";
        }
        return raw.trim();
    }
}
