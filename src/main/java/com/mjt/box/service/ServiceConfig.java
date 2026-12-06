package com.mjt.box.service;

import java.util.Locale;
import java.util.Objects;

/**
 * Cấu hình cho một dịch vụ tích hợp (SSH / SFTP / FTP) trong thư mục config/service/.
 */
public class ServiceConfig {

    private final ServiceType type;
    private final boolean enabled;
    private final boolean smartPlexRoute;
    private final String username;
    private final String password;
    private final String ip;
    private final String portRaw;
    private final int explicitPort;
    private final int maxSessions;
    private final String rootDir;
    private final boolean readOnly;
    private final String shellMode;
    private final String authorizedKeysFile;
    private final String passivePorts;
    private final String passiveExternalAddress;
    private final boolean allowAnonymous;
    private final String displayHost;
    private final String promptSymbol;

    public ServiceConfig(ServiceType type, boolean enabled, boolean smartPlexRoute,
                         String username, String password, String ip,
                         String portRaw, int explicitPort, int maxSessions,
                         String rootDir, boolean readOnly, String shellMode,
                         String authorizedKeysFile, String passivePorts,
                         String passiveExternalAddress, boolean allowAnonymous) {
        this(type, enabled, smartPlexRoute, username, password, ip,
                portRaw, explicitPort, maxSessions, rootDir, readOnly, shellMode,
                authorizedKeysFile, passivePorts, passiveExternalAddress, allowAnonymous,
                "", "auto");
    }

    public ServiceConfig(ServiceType type, boolean enabled, boolean smartPlexRoute,
                         String username, String password, String ip,
                         String portRaw, int explicitPort, int maxSessions,
                         String rootDir, boolean readOnly, String shellMode,
                         String authorizedKeysFile, String passivePorts,
                         String passiveExternalAddress, boolean allowAnonymous,
                         String displayHost, String promptSymbol) {
        this.type = Objects.requireNonNull(type, "type");
        this.enabled = enabled;
        this.smartPlexRoute = smartPlexRoute;
        this.username = username != null ? username.trim() : "";
        this.password = password != null ? password : "";
        String normIp = ip != null ? ip.trim() : "";
        this.ip = (normIp.isEmpty() || "auto".equalsIgnoreCase(normIp)) ? "127.0.0.1" : normIp;
        this.portRaw = (portRaw == null || portRaw.trim().isEmpty()) ? "auto" : portRaw.trim();
        this.explicitPort = explicitPort;
        this.maxSessions = Math.max(0, maxSessions);
        String normRoot = rootDir != null ? rootDir.trim() : "";
        this.rootDir = normRoot.isEmpty() ? "auto" : normRoot;
        this.readOnly = readOnly;
        String normShell = shellMode != null ? shellMode.trim().toLowerCase(Locale.ROOT) : "auto";
        this.shellMode = normShell.isEmpty() ? "auto" : normShell;
        this.authorizedKeysFile = authorizedKeysFile != null ? authorizedKeysFile.trim() : "";
        String normPassive = passivePorts != null ? passivePorts.trim() : "auto";
        this.passivePorts = normPassive.isEmpty() ? "auto" : normPassive;
        this.passiveExternalAddress = passiveExternalAddress != null ? passiveExternalAddress.trim() : "";
        this.allowAnonymous = allowAnonymous;
        this.displayHost = displayHost != null ? displayHost.trim() : "";
        String normPromptSym = promptSymbol != null ? promptSymbol.trim() : "auto";
        this.promptSymbol = normPromptSym.isEmpty() ? "auto" : normPromptSym;
    }

    public ServiceType getType() { return type; }
    public boolean isEnabled() { return enabled; }
    public boolean isSmartPlexRoute() { return smartPlexRoute; }
    public String getUsername() { return username; }
    public String getPassword() { return password; }
    public String getIp() { return ip; }
    public String getPortRaw() { return portRaw; }
    public int getExplicitPort() { return explicitPort; }
    public boolean isPortAuto() { return explicitPort <= 0; }
    public int getMaxSessions() { return maxSessions; }
    public String getRootDir() { return rootDir; }
    public boolean isReadOnly() { return readOnly; }
    public String getShellMode() { return shellMode; }
    public String getAuthorizedKeysFile() { return authorizedKeysFile; }
    public String getPassivePorts() { return passivePorts; }
    public String getPassiveExternalAddress() { return passiveExternalAddress; }
    public boolean isAllowAnonymous() { return allowAnonymous; }
    public String getDisplayHost() { return displayHost; }
    public String getPromptSymbol() { return promptSymbol; }

    /**
     * Trả về tên miền / địa chỉ chữ (nếu được cấu hình trong server.conf) hoặc địa chỉ IP số để hiển thị prompt.
     */
    public String resolvePromptHost() {
        if (!displayHost.isEmpty()) {
            return displayHost;
        }
        if (!ip.isEmpty() && !"0.0.0.0".equals(ip) && !"::".equals(ip) && !"*".equals(ip)) {
            return ip;
        }
        return "127.0.0.1";
    }

    public boolean hasValidPasswordCredentials() {
        return !username.isEmpty() && !password.isEmpty();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ServiceConfig)) return false;
        ServiceConfig that = (ServiceConfig) o;
        return enabled == that.enabled
                && smartPlexRoute == that.smartPlexRoute
                && explicitPort == that.explicitPort
                && maxSessions == that.maxSessions
                && readOnly == that.readOnly
                && allowAnonymous == that.allowAnonymous
                && type == that.type
                && Objects.equals(username, that.username)
                && Objects.equals(password, that.password)
                && Objects.equals(ip, that.ip)
                && Objects.equals(portRaw, that.portRaw)
                && Objects.equals(rootDir, that.rootDir)
                && Objects.equals(shellMode, that.shellMode)
                && Objects.equals(authorizedKeysFile, that.authorizedKeysFile)
                && Objects.equals(passivePorts, that.passivePorts)
                && Objects.equals(passiveExternalAddress, that.passiveExternalAddress)
                && Objects.equals(displayHost, that.displayHost)
                && Objects.equals(promptSymbol, that.promptSymbol);
    }

    @Override
    public int hashCode() {
        return Objects.hash(type, enabled, smartPlexRoute, username, password, ip,
                portRaw, explicitPort, maxSessions, rootDir, readOnly, shellMode,
                authorizedKeysFile, passivePorts, passiveExternalAddress, allowAnonymous,
                displayHost, promptSymbol);
    }
}
