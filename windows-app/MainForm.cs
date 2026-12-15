using System;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Linq;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

namespace ClipBridgeWin;

public sealed class MainForm : Form
{
    private const int WM_CLIPBOARDUPDATE = 0x031D;
    private const string RunRegPath = @"SOFTWARE\Microsoft\Windows\CurrentVersion\Run";
    private const string RunValueName = "ClipBridgeWin";

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool AddClipboardFormatListener(IntPtr hwnd);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool RemoveClipboardFormatListener(IntPtr hwnd);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool DestroyIcon(IntPtr hIcon);

    private readonly AppConfig _cfg;
    private SyncEngine _engine;

    private readonly NotifyIcon _trayIcon;
    private readonly Icon _appIcon;
    private readonly ToolStripMenuItem _pauseMenuItem;
    private readonly ToolStripMenuItem _autoStartMenuItem;

    private readonly TextBox _txtDeviceName;
    private readonly TextBox _txtSecretKey;
    private readonly CheckBox _chkWifi;
    private readonly CheckBox _chkBluetooth;
    private readonly CheckBox _chkAutoStart;
    private readonly ListView _lvPeers;
    private readonly TextBox _txtLogs;
    private readonly Label _lblStatus;

    private bool _reallyExiting;
    private bool _suppressClipEvent;

    public MainForm()
    {
        _cfg = AppConfig.Load();
        _appIcon = CreateClipboardIcon();

        Text = "ClipBridge — 跨设备剪贴板互通 (Wi-Fi + 蓝牙)";
        Icon = _appIcon;
        Size = new Size(680, 560);
        MinimumSize = new Size(620, 480);
        StartPosition = FormStartPosition.CenterScreen;

        // Top config panel
        var topPanel = new GroupBox
        {
            Text = "基础设置（修改后点击“保存并重启服务”生效）",
            Dock = DockStyle.Top,
            Height = 148,
            Padding = new Padding(10)
        };

        var lblName = new Label { Text = "本机名称：", Left = 14, Top = 28, Width = 75 };
        _txtDeviceName = new TextBox { Left = 92, Top = 24, Width = 200, Text = _cfg.DeviceName };

        var lblKey = new Label { Text = "同步密钥：", Left = 310, Top = 28, Width = 75 };
        _txtSecretKey = new TextBox { Left = 388, Top = 24, Width = 240, Text = _cfg.SecretKey };

        _chkWifi = new CheckBox { Text = "启用 Wi-Fi 局域网互通", Left = 14, Top = 62, Width = 175, Checked = _cfg.EnableWifi };
        _chkBluetooth = new CheckBox { Text = "启用原生蓝牙 SPP 直连", Left = 198, Top = 62, Width = 185, Checked = _cfg.EnableBluetooth };
        _chkAutoStart = new CheckBox { Text = "开机自动最小化启动", Left = 392, Top = 62, Width = 175, Checked = IsAutoStartEnabled() };
        _chkAutoStart.CheckedChanged += (_, _) => SetAutoStart(_chkAutoStart.Checked);

        var btnSave = new Button { Text = "保存并重启服务", Left = 14, Top = 98, Width = 130, Height = 32 };
        btnSave.Click += (_, _) => SaveAndRestart();

        var btnPush = new Button { Text = "立即推送剪贴板", Left = 156, Top = 98, Width = 130, Height = 32 };
        btnPush.Click += (_, _) => ManualPushClipboard();

        var btnFirewall = new Button { Text = "一键放行防火墙", Left = 298, Top = 98, Width = 130, Height = 32 };
        btnFirewall.Click += (_, _) => AddFirewallRules();

        var btnClearLog = new Button { Text = "清空日志", Left = 440, Top = 98, Width = 90, Height = 32 };
        btnClearLog.Click += (_, _) => _txtLogs.Clear();

        topPanel.Controls.AddRange(new Control[]
        {
            lblName, _txtDeviceName, lblKey, _txtSecretKey,
            _chkWifi, _chkBluetooth, _chkAutoStart,
            btnSave, btnPush, btnFirewall, btnClearLog
        });

        // Middle peer list
        var peerGroup = new GroupBox
        {
            Text = "在线设备（支持 Win10 ↔ 手机、多设备同时互通）",
            Dock = DockStyle.Top,
            Height = 145,
            Padding = new Padding(8)
        };
        _lvPeers = new ListView
        {
            Dock = DockStyle.Fill,
            View = View.Details,
            FullRowSelect = true,
            GridLines = true
        };
        _lvPeers.Columns.Add("设备名称", 180);
        _lvPeers.Columns.Add("连接方式", 110);
        _lvPeers.Columns.Add("地址 / MAC", 170);
        _lvPeers.Columns.Add("最近活跃", 140);
        peerGroup.Controls.Add(_lvPeers);

        // Bottom log box
        var logGroup = new GroupBox
        {
            Text = "实时同步日志",
            Dock = DockStyle.Fill,
            Padding = new Padding(8)
        };
        _txtLogs = new TextBox
        {
            Dock = DockStyle.Fill,
            Multiline = true,
            ReadOnly = true,
            ScrollBars = ScrollBars.Vertical,
            BackColor = Color.FromArgb(248, 249, 250),
            Font = new Font("Consolas", 9.5f)
        };
        logGroup.Controls.Add(_txtLogs);

        _lblStatus = new Label
        {
            Dock = DockStyle.Bottom,
            Height = 26,
            TextAlign = ContentAlignment.MiddleLeft,
            Padding = new Padding(8, 0, 0, 0),
            BackColor = Color.FromArgb(236, 240, 245),
            Text = "状态：正在初始化..."
        };

        Controls.Add(logGroup);
        Controls.Add(peerGroup);
        Controls.Add(topPanel);
        Controls.Add(_lblStatus);

        // System Tray Menu
        var menu = new ContextMenuStrip();
        menu.Items.Add("打开主界面", null, (_, _) => ShowMainWindow());
        menu.Items.Add("立即推送剪贴板", null, (_, _) => ManualPushClipboard());
        _pauseMenuItem = new ToolStripMenuItem("暂停同步", null, (_, _) => TogglePause());
        menu.Items.Add(_pauseMenuItem);
        _autoStartMenuItem = new ToolStripMenuItem("开机自启动", null, (_, _) =>
        {
            bool next = !_autoStartMenuItem.Checked;
            SetAutoStart(next);
            _chkAutoStart.Checked = next;
        })
        { Checked = IsAutoStartEnabled() };
        menu.Items.Add(_autoStartMenuItem);
        menu.Items.Add("一键放行防火墙", null, (_, _) => AddFirewallRules());
        menu.Items.Add(new ToolStripSeparator());
        menu.Items.Add("退出 ClipBridge", null, (_, _) => ExitApp());

        _trayIcon = new NotifyIcon
        {
            Icon = _appIcon,
            Text = "ClipBridge 剪贴板同步",
            ContextMenuStrip = menu,
            Visible = true
        };
        _trayIcon.DoubleClick += (_, _) => ShowMainWindow();

        _engine = new SyncEngine(_cfg, WriteClipboardFromSync, AppendLog, RefreshPeersUi);
    }

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        AddClipboardFormatListener(Handle);
        try
        {
            if (Clipboard.ContainsText())
                _engine.SeedInitialHash(Clipboard.GetText());
        }
        catch { }

        _engine.Start();
        RefreshPeersUi();
    }

    protected override void OnShown(EventArgs e)
    {
        base.OnShown(e);
        var args = Environment.GetCommandLineArgs();
        if (_cfg.StartMinimized || args.Any(a => a.Equals("--minimized", StringComparison.OrdinalIgnoreCase)))
        {
            Hide();
        }
    }

    protected override void WndProc(ref Message m)
    {
        if (m.Msg == WM_CLIPBOARDUPDATE && !_suppressClipEvent)
        {
            var text = TryReadClipboardText();
            if (!string.IsNullOrEmpty(text))
            {
                _engine.OnLocalClipboardChanged(text);
            }
        }
        base.WndProc(ref m);
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        if (!_reallyExiting && e.CloseReason == CloseReason.UserClosing)
        {
            e.Cancel = true;
            Hide();
            _trayIcon.ShowBalloonTip(1500, "ClipBridge 已最小化到托盘", "后台继续保持 Wi-Fi 与蓝牙剪贴板同步。", ToolTipIcon.Info);
            return;
        }
        RemoveClipboardFormatListener(Handle);
        _engine.Dispose();
        _trayIcon.Visible = false;
        _trayIcon.Dispose();
        _appIcon.Dispose();
        base.OnFormClosing(e);
    }

    private void ShowMainWindow()
    {
        Show();
        WindowState = FormWindowState.Normal;
        Activate();
    }

    private void ExitApp()
    {
        _reallyExiting = true;
        Close();
    }

    private void TogglePause()
    {
        _engine.IsPaused = !_engine.IsPaused;
        _pauseMenuItem.Text = _engine.IsPaused ? "恢复同步" : "暂停同步";
        AppendLog(_engine.IsPaused ? "[系统] 已暂停剪贴板同步" : "[系统] 已恢复剪贴板同步");
        RefreshPeersUi();
    }

    private void SaveAndRestart()
    {
        _cfg.DeviceName = string.IsNullOrWhiteSpace(_txtDeviceName.Text) ? Environment.MachineName : _txtDeviceName.Text.Trim();
        _cfg.SecretKey = string.IsNullOrWhiteSpace(_txtSecretKey.Text) ? "MyClipBridgeSecret2026" : _txtSecretKey.Text.Trim();
        _cfg.EnableWifi = _chkWifi.Checked;
        _cfg.EnableBluetooth = _chkBluetooth.Checked;
        _cfg.Save();

        _engine.Stop();
        _engine.Dispose();
        _engine = new SyncEngine(_cfg, WriteClipboardFromSync, AppendLog, RefreshPeersUi);
        var cur = TryReadClipboardText();
        if (!string.IsNullOrEmpty(cur)) _engine.SeedInitialHash(cur);
        _engine.Start();
        AppendLog("[系统] 配置已保存，同步服务已重启。");
        RefreshPeersUi();
    }

    private void ManualPushClipboard()
    {
        var text = TryReadClipboardText();
        if (string.IsNullOrEmpty(text))
        {
            AppendLog("[提示] 当前剪贴板为空或非文本。");
            return;
        }
        _engine.OnLocalClipboardChanged(text, force: true);
    }

    private string? TryReadClipboardText()
    {
        for (int i = 0; i < 5; i++)
        {
            try
            {
                if (Clipboard.ContainsText())
                    return Clipboard.GetText();
                return null;
            }
            catch
            {
                Thread.Sleep(25);
            }
        }
        return null;
    }

    private void WriteClipboardFromSync(string text)
    {
        if (InvokeRequired)
        {
            BeginInvoke(() => WriteClipboardFromSync(text));
            return;
        }

        _suppressClipEvent = true;
        try
        {
            for (int i = 0; i < 5; i++)
            {
                try
                {
                    Clipboard.SetText(text);
                    break;
                }
                catch
                {
                    Thread.Sleep(25);
                }
            }
        }
        finally
        {
            _suppressClipEvent = false;
        }
    }

    private void AppendLog(string message)
    {
        if (IsDisposed) return;
        if (InvokeRequired)
        {
            BeginInvoke(() => AppendLog(message));
            return;
        }
        var line = $"[{DateTime.Now:HH:mm:ss}] {message}{Environment.NewLine}";
        _txtLogs.AppendText(line);
    }

    private void RefreshPeersUi()
    {
        if (IsDisposed) return;
        if (InvokeRequired)
        {
            BeginInvoke(RefreshPeersUi);
            return;
        }

        var peers = _engine.GetAllPeers();
        _lvPeers.BeginUpdate();
        _lvPeers.Items.Clear();
        foreach (var p in peers)
        {
            var item = new ListViewItem(p.Name);
            item.SubItems.Add(p.Channel);
            item.SubItems.Add(p.Address);
            item.SubItems.Add(p.LastSeenUtc.ToLocalTime().ToString("HH:mm:ss"));
            _lvPeers.Items.Add(item);
        }
        _lvPeers.EndUpdate();

        string state = _engine.IsPaused ? "已暂停" : "运行中";
        _lblStatus.Text = $"状态：{state} | 在线设备：{peers.Count} 台 | 本机：{_cfg.DeviceName} | 端口：UDP {_cfg.UdpPort} / TCP {_cfg.TcpPort}";
        _trayIcon.Text = $"ClipBridge ({state}, {peers.Count}台在线)";
    }

    private static bool IsAutoStartEnabled()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunRegPath, false);
            return key?.GetValue(RunValueName) != null;
        }
        catch
        {
            return false;
        }
    }

    private void SetAutoStart(bool enable)
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunRegPath, true);
            if (key == null) return;
            if (enable)
            {
                var exe = Environment.ProcessPath;
                if (!string.IsNullOrEmpty(exe))
                    key.SetValue(RunValueName, $"\"{exe}\" --minimized");
            }
            else
            {
                key.DeleteValue(RunValueName, false);
            }
            _autoStartMenuItem.Checked = enable;
        }
        catch (Exception ex)
        {
            AppendLog($"[自启设置失败] {ex.Message}");
        }
    }

    private void AddFirewallRules()
    {
        try
        {
            var cmd =
                $"/c netsh advfirewall firewall delete rule name=\"ClipBridge_TCP\" >nul 2>&1 & " +
                $"netsh advfirewall firewall delete rule name=\"ClipBridge_UDP\" >nul 2>&1 & " +
                $"netsh advfirewall firewall add rule name=\"ClipBridge_TCP\" dir=in action=allow protocol=TCP localport={_cfg.TcpPort} & " +
                $"netsh advfirewall firewall add rule name=\"ClipBridge_UDP\" dir=in action=allow protocol=UDP localport={_cfg.UdpPort}";

            var psi = new ProcessStartInfo("cmd.exe", cmd)
            {
                Verb = "runas",
                UseShellExecute = true,
                WindowStyle = ProcessWindowStyle.Hidden
            };
            using var proc = Process.Start(psi);
            proc?.WaitForExit(5000);
            AppendLog($"[防火墙] 已尝试放行入站端口 TCP:{_cfg.TcpPort} / UDP:{_cfg.UdpPort}。");
        }
        catch (Exception ex)
        {
            AppendLog($"[防火墙] 未能完成提权放行（如已取消 UAC 可忽略）: {ex.Message}");
        }
    }

    private static Icon CreateClipboardIcon()
    {
        using var bmp = new Bitmap(32, 32);
        using (var g = Graphics.FromImage(bmp))
        {
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.Clear(Color.Transparent);
            using var bgBrush = new SolidBrush(Color.FromArgb(26, 115, 232));
            g.FillEllipse(bgBrush, 1, 1, 30, 30);

            using var whitePen = new Pen(Color.White, 2.2f);
            g.DrawRectangle(whitePen, 9, 9, 14, 16);
            using var clipBrush = new SolidBrush(Color.White);
            g.FillRectangle(clipBrush, 12, 6, 8, 4);
            g.DrawLine(whitePen, 12, 15, 20, 15);
            g.DrawLine(whitePen, 12, 19, 18, 19);
        }

        IntPtr hIcon = bmp.GetHicon();
        try
        {
            using var temp = Icon.FromHandle(hIcon);
            return (Icon)temp.Clone();
        }
        finally
        {
            DestroyIcon(hIcon);
        }
    }
}
