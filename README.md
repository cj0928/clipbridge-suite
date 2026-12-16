# ClipBridge — Windows + Android 跨设备剪贴板同步套件（Wi-Fi + 原生蓝牙双模）

一套免第三方云服务、纯本地局域网 + 离线原生蓝牙 SPP 的跨设备剪贴板互通工具。支持多设备全对等实时双向同步，在同局域网下优先走高速 Wi-Fi，断网或户外无 Wi-Fi 环境下自动无缝切换至原生蓝牙直连。

---

## 核心特性

* **双模全对等架构**：支持 `电脑 ↔ 手机`、`手机 ↔ 手机` 多台设备同时在线互通。同一局域网内优先通过 UDP 发现 + TCP 传输；无 Wi-Fi 时自动回退至原生蓝牙 RFCOMM/SPP 通道，并自动去重防止重复写入。
* **零轮询高效监听**：
  * **Windows 端（C# / .NET 8）**：驻留右下角系统托盘，基于 Win32 `AddClipboardFormatListener` 事件驱动零轮询监听；自动写入 Windows 10/11 `Win + V` 剪贴板历史记录（兼容小狼毫、微软拼音、搜狗等各类输入法）；内置一键放行防火墙与开机静默自启。
  * **Android 端（Kotlin + LSPosed）**：通过 LSPosed 极简 Hook 系统框架 `ClipboardService` 仅放行本应用读取后台剪贴板，彻底绕过 Android 10+ 及 ColorOS / HyperOS 的后台剪贴板隐私拦截，实现锁屏与后台全自动双向同步。
  * **无 Root 兼容模式**：未 Root 或未安装 LSPosed 的安卓设备同样可直接安装使用，支持通过通知栏快捷按钮或系统分享菜单一键发送剪贴板。
* **代理与虚拟网卡兼容**：内置虚拟网卡过滤机制，自动识别并跳过 `FlClash`、`Clash`、`Wintun`、`WireGuard`、`Tailscale` 等 TUN 虚拟网卡及 `198.18.x.x` Fake-IP 网段，直接绑定物理局域网网卡发送定向广播与单播回包，配合 Android `WifiManager.MulticastLock` 穿透 Wi-Fi 芯片省电广播丢包。
* **端到端签名校验**：所有局域网与蓝牙通信帧均使用自定义同步密钥进行 HMAC-SHA256 签名验证，防止局域网内未知设备伪造注入。

---

## 一、快速安装（普通用户推荐）

无需安装 Visual Studio 或 Android Studio，直接前往本仓库右侧的 **[Releases](../../releases)** 页面下载最新编译好的成品：

1. **Windows 端**：下载 `ClipBridgeWin.exe`（单文件独立版，无需额外安装运行库）。
2. **Android 端**：下载 `ClipBridge-LSPosed.apk`。

---

## 二、配置与使用指南

### 1. 修改默认同步密钥（重要）
初次启动后，**请务必修改默认的同步密钥**（默认值为 `MyClipBridgeSecret2026`），确保所有需要互通的电脑和手机填写完全一致的自定义密钥，避免在公共 Wi-Fi 下与他人的默认配置发生串连。

### 2. Windows 10 / 11 配置
1. 双击运行 `ClipBridgeWin.exe`。
2. 首次运行点击界面上的 **一键放行防火墙**（放行入站 `UDP:52888` 与 `TCP:52889` 端口）。
3. 确认当前连接的 Wi-Fi 网络类型已设为 **专用网络**（Windows 设置 → 网络和 Internet → WLAN → 点击当前网络）。
4. 如需日常静默驻留，勾选 **开机自动最小化启动**；点击窗口右上角 `×` 会最小化到右下角系统托盘（右键托盘图标可随时打开主界面或彻底退出）。

### 3. Android 端配置（Root + LSPosed 全自动模式）
1. 安装 `ClipBridge-LSPosed.apk`，打开 **LSPosed 管理器 → 模块**，启用 `ClipBridge` 并仅勾选 **系统框架（System Framework）** 作用域，随后**重启一次手机**使 Hook 生效。
2. 开机后打开 `ClipBridge`，顶部状态栏显示 `[LSPosed全自动]` 即表示激活成功。
3. 授予通知与附近设备（蓝牙）权限，点击 **选择蓝牙直连设备** 勾选已与手机配对的电脑，点击 **启动 / 应用配置**。
4. **国产 ROM 后台保活（ColorOS / HyperOS 等）**：
   * 进入系统设置 → 应用管理 → `ClipBridge` → 耗电管理，开启 **允许完全后台行为** 与 **允许自启动**。
   * 在最近任务（多任务）界面点击 `ClipBridge` 卡片右上角 **锁定**，防止日常点击“一键清理”时误杀后台同步服务。

### 4. 开启代理软件（FlClash / Clash 等）时的共存设置
若电脑或手机开启了虚拟网卡（TUN 模式）代理，请确保局域网流量直连：
* **Windows 端（FlClash / Clash Verge 等）**：出站模式保持 **规则（Rule）**（勿用全局模式），在虚拟网卡设置中开启 **绕过私有路由地址**，或将 `192.168.0.0/16` 与 `ClipBridgeWin.exe` 设为 `DIRECT` 直连。
* **Android 端**：在代理客户端的 **分应用代理（访问控制）** 中，将 `ClipBridge` 设为 **绕过代理（不走代理）**，并开启 **绕过局域网地址**。

---

## 三、开发者自编译（GitHub Actions）

如果你 Fork 本仓库并修改了源码，无需本地搭建环境即可通过内置的工作流自动构建：

1. 进入自己仓库顶部的 **Actions** 选项卡，启用工作流。
2. 每次向 `main` 分支推送代码会自动验证编译 Windows `.exe` 与 Android `.apk`。
3. 需要生成公开下载的 Release 版本时，在 **Actions → Build ClipBridge → Run workflow** 中输入版本号（如 `v2.0.0`）运行，或在仓库推送 `v*` 标签，系统会自动打包并发布到 **Releases** 页面。

---

## 开源协议

本项目基于仓库根目录中的 `LICENSE` 协议开源，欢迎提交 Issue 或 Pull Request。
