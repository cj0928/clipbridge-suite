package com.clipbridge.app.xposed;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 极简 LSPosed Hook：
 * 1. 在系统框架 (android) 中仅对 com.clipbridge.app 放行 ClipboardService 后台剪贴板访问校验；
 * 2. 在本应用进程中标记 ModuleStatus.isLSPosedActive() = true。
 * 所有网络与蓝牙逻辑均运行在独立 App 进程中，绝不阻塞 system_server。
 */
public class ClipBridgeHook implements IXposedHookLoadPackage {
    private static final String TARGET_PACKAGE = "com.clipbridge.app";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (lpparam == null || lpparam.packageName == null) {
            return;
        }

        if (TARGET_PACKAGE.equals(lpparam.packageName)) {
            hookSelfStatus(lpparam.classLoader);
            return;
        }

        if ("android".equals(lpparam.packageName)) {
            hookSystemClipboard(lpparam.classLoader);
        }
    }

    private void hookSelfStatus(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(
                "com.clipbridge.app.ModuleStatus",
                cl,
                "isLSPosedActive",
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        param.setResult(Boolean.TRUE);
                    }
                }
            );
        } catch (Throwable t) {
            XposedBridge.log("ClipBridgeHook self-status error: " + t);
        }
    }

    private void hookSystemClipboard(ClassLoader cl) {
        String[] candidateClasses = new String[] {
            "com.android.server.clipboard.ClipboardService",
            "com.android.server.clipboard.ClipboardService$ClipboardImpl"
        };
        String[] candidateMethods = new String[] {
            "clipboardAccessAllowed",
            "isClipboardAccessAllowed"
        };

        XC_MethodHook allowOurPackageHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args == null) return;
                for (Object arg : param.args) {
                    if (TARGET_PACKAGE.equals(arg)) {
                        param.setResult(Boolean.TRUE);
                        return;
                    }
                }
            }
        };

        for (String clsName : candidateClasses) {
            try {
                Class<?> cls = XposedHelpers.findClassIfExists(clsName, cl);
                if (cls == null) continue;
                for (String methodName : candidateMethods) {
                    try {
                        XposedBridge.hookAllMethods(cls, methodName, allowOurPackageHook);
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable t) {
                XposedBridge.log("ClipBridgeHook system clipboard hook error on " + clsName + ": " + t);
            }
        }
    }
}
