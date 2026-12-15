# ClipBridge Suite — Windows 托盘程序 + Android LSPosed 模块（Wi-Fi & 原生蓝牙双模多设备互通）

本项目是一套免第三方云服务、纯本地局域网 + 离线原生蓝牙的跨设备剪贴板互通套件：
* **Windows 端（C# / .NET 8）**：右下角系统托盘常驻、Win32 事件驱动零轮询、自动写入 Win10/11 `Win+V` 历史记录（兼容小狼毫、微软拼音、搜狗等全部输入法）、原生 WinRT 蓝牙 SPP（无需再建虚拟 COM 端口）、内置一键放行防火墙与开机自启。
* **Android 端（Kotlin + LSPosed）**：极简 Hook 系统框架 `ClipboardService` 仅放行本应用，彻底绕过 ColorOS/HyperOS 后台剪贴板拦截；同时完整兼容**未 Root / 未装 LSPosed 的安卓手机**（通过通知栏按钮、下拉控制中心磁贴、系统分享菜单一键发送）。
* **全对等多设备互通**：支持 **电脑 ↔ 手机**、**手机 ↔ 手机**、**多台设备同时在线**，有 Wi-Fi 优先走局域网，断网自动无缝切原生蓝牙 SPP。

---

## 一、免安装开发环境：GitHub Actions 一键云端编译

电脑不需要安装 Visual Studio 或 Android Studio，只需 3 分钟用 GitHub 免费服务器自动产出 `.exe` 和 `.apk`：

1. 在 GitHub 新建一个私有仓库（例如 `clipbridge-suite`）。
2. 解压本压缩包，把 `ClipBridge-Suite` **文件夹里面**的所有内容（`windows-app`、`android-app`、`.github`、`README.md`）上传到仓库根目录并提交。
3. 打开仓库顶部的 **Actions** 选项卡，等待或手动点击 **Build ClipBridge (Windows EXE + Android LSPosed APK) → Run workflow**。
4. 约 3 分钟后出现绿色对勾，点进该次运行记录，在页面底部 **Artifacts** 分别下载：
   * `ClipBridge-Windows-x64`（解压得 `ClipBridgeWin.exe`，免安装双击即用）
   * `ClipBridge-Android-LSPosed`（解压得 `ClipBridge-LSPosed.apk`，可直接安装到手机）

---

## 二、Windows 端使用步骤

1. 双击 `ClipBridgeWin.exe` 运行（无需安装 Python 或 .NET 运行时）。
2. 首次运行建议点击界面上的 **“一键放行防火墙”**（授权 UAC 后自动放行 UDP `52888` 和 TCP `52889`）。
3. 如需无 Wi-Fi 蓝牙互通：只需在 Win10 系统蓝牙设置中与手机完成常规配对即可，**不再需要手动添加 COM3 等虚拟串口**。
4. 勾选 **“开机自动最小化启动”**，关闭窗口后程序会自动隐藏在右下角系统托盘静默运行。

---

## 三、Android 端使用步骤

### 1. 已 Root + LSPosed 手机（如一加 12，全自动后台无感同步）
1. 安装 `ClipBridge-LSPosed.apk`。
2. 打开 **LSPosed 管理器 → 模块 → ClipBridge**，开启模块开关，勾选作用域：
   * **系统框架 (`android`)**（必选）
   * **ClipBridge (`com.clipbridge.app`)**（必选，用于界面显示激活状态）
3. 重启手机使模块生效。
4. 打开 **ClipBridge**，顶部会显示绿色 **“LSPosed 模块已激活”**；授予蓝牙与通知权限，确认密钥与电脑一致，点击 **“选择蓝牙直连设备”** 勾选已配对的电脑（或其他手机），点击 **“启动 / 应用配置”** 即可。
5. 建议在系统电池管理或 Scene 中将 ClipBridge 设为“允许后台运行 / 电池无限制”。

### 2. 未 Root / 未装 LSPosed 的普通安卓手机（通用兼容模式）
1. 直接安装同一个 `ClipBridge-LSPosed.apk`，打开后授予蓝牙与通知权限，填入相同密钥并点击 **“启动 / 应用配置”**。
2. **接收（电脑/其他手机 → 本机）**：全自动写入系统剪贴板。
3. **发送（本机 → 电脑/其他手机）**：点击常驻通知栏的 **“推送剪贴板”** 按钮、添加下拉控制中心 **“推送剪贴板”** 磁贴，或选中文字 → **分享 → ClipBridge** 即可一键同步。
