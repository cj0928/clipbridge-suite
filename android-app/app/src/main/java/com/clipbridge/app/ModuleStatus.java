package com.clipbridge.app;

public final class ModuleStatus {
    private ModuleStatus() {
    }

    /**
     * 当 LSPosed 勾选了 ClipBridge（或系统框架）作用域时，ClipBridgeHook 会将此方法 Hook 为返回 true。
     */
    public static boolean isLSPosedActive() {
        return false;
    }
}
