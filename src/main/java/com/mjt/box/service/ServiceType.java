package com.mjt.box.service;

/**
 * Định danh các dịch vụ tích hợp sẵn trong MJT Box (SSH, SFTP, FTP).
 */
public enum ServiceType {
    SSH("ssh", "ssh-config", 22, new int[]{2222, 2223, 22022}),
    SFTP("sftp", "sftp-config", 22, new int[]{2222, 2223, 22022}),
    FTP("ftp", "ftp-config", 21, new int[]{2121, 2122, 21021});

    private final String id;
    private final String baseFileName;
    private final int standardPort;
    private final int[] fallbackPorts;

    ServiceType(String id, String baseFileName, int standardPort, int[] fallbackPorts) {
        this.id = id;
        this.baseFileName = baseFileName;
        this.standardPort = standardPort;
        this.fallbackPorts = fallbackPorts;
    }

    public String getId() {
        return id;
    }

    public String getConfigFileName() {
        return baseFileName + ".conf";
    }

    public String getBaseFileName() {
        return baseFileName;
    }

    public int getStandardPort() {
        return standardPort;
    }

    public int[] getFallbackPorts() {
        return fallbackPorts.clone();
    }
}
