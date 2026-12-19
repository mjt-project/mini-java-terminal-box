# PaperPortBridge.java
**Purpose**: Netty pipeline bridge on port 25565. Intercepts Minecraft handshakes and forwards non-Minecraft traffic to the internal SmartMultiplexer.