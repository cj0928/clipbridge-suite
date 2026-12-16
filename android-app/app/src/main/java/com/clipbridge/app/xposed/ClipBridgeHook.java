package com.clipbridge.app.xposed;

import android.content.Context;
import android.os.Binder;

import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class ClipBridgeHook implements IXposedHookLoadPackage {

    private static final String TARGET_PKG = "com.clipbridge.app";

    private static final String[] VENDOR_CLASSES = {
        "com.android.server.clipboard.ClipboardServiceStubImpl",
        "com.android.server.clipboard.ClipboardServiceInjector",
        "com.miui.server.clipboard.MiuiClipboardService"
    };

    private static final String[] GATE_METHODS = {
        "clipboardAccessAllowed",
        "isClipboardAccessAllowed",
        "checkClipboardAccess",
        "checkProviderWakePathForClipboard"
    };

    private volatile int cachedTargetUid = -1;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"android".equals(lpparam.packageName)) {
            return;
        }

        ClassLoader cl = lpparam.classLoader;

        // 1. 挂钩 AOSP 原生 ClipboardService（hookAllMethods 自动兼容 Android 12~17 所有参数重载）
        try {
            Class<?> aospService = XposedHelpers.findClass(
                "com.android.server.clipboard.ClipboardService",
                cl
            );
            hookGateMethods(aospService, cl);
            XposedBridge.log("ClipBridge: 已挂钩 AOSP ClipboardService");
        } catch (Throwable t) {
            XposedBridge.log("ClipBridge: AOSP ClipboardService 挂钩失败 -> " + t.getMessage());
        }

        // 2. 探测并挂钩小米 HyperOS / MIUI 厂商剪贴板桩层
        for (String clsName : VENDOR_CLASSES) {
            Class<?> vendorCls = XposedHelpers.findClassIfExists(clsName, cl);
            if (vendorCls == null) {
                continue;
            }
            try {
                hookGateMethods(vendorCls, cl);
                XposedBridge.log("ClipBridge: 已挂钩厂商剪贴板类 " + clsName);
            } catch (Throwable t) {
                XposedBridge.log("ClipBridge: 厂商类 " + clsName + " 挂钩异常 -> " + t.getMessage());
            }
        }
    }

    private void hookGateMethods(Class<?> clazz, final ClassLoader cl) {
        for (String methodName : GATE_METHODS) {
            try {
                Set<XC_MethodHook.Unhook> hooked = XposedBridge.hookAllMethods(
                    clazz,
                    methodName,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (isTargetCaller(param.args, cl)) {
                                param.setResult(true);
                            }
                        }
                    }
                );
                if (hooked != null && !hooked.isEmpty()) {
                    XposedBridge.log(
                        "ClipBridge: -> 已放行 " + clazz.getSimpleName() + "#" + methodName
                            + " (" + hooked.size() + " 个重载)"
                    );
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private boolean isTargetCaller(Object[] args, ClassLoader cl) {
        if (args != null) {
            for (Object arg : args) {
                if (arg instanceof String && TARGET_PKG.equals(arg)) {
                    return true;
                }
            }
        }
        int callingUid = Binder.getCallingUid();
        if (callingUid <= 1000) {
            return false;
        }
        int targetUid = resolveTargetUid(cl);
        return targetUid > 0 && callingUid == targetUid;
    }

    private int resolveTargetUid(ClassLoader cl) {
        if (cachedTargetUid > 0) {
            return cachedTargetUid;
        }
        try {
            Class<?> atClass = XposedHelpers.findClass("android.app.ActivityThread", cl);
            Context app = (Context) XposedHelpers.callStaticMethod(atClass, "currentApplication");
            if (app != null) {
                int uid = app.getPackageManager().getApplicationInfo(TARGET_PKG, 0).uid;
                if (uid > 0) {
                    cachedTargetUid = uid;
                    return uid;
                }
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }
}
