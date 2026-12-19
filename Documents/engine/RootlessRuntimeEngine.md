# RootlessRuntimeEngine.java
**Purpose**: Non-ptrace user-space execution backend. Uses `LD_PRELOAD` (fakechroot/fakeroot-tcp) as a fallback when ptrace is blocked.