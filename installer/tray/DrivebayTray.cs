// Drivebay system tray. Built with the .NET Framework csc.exe that ships on
// Windows (C# 5). No extra runtime is copied into the installer.
using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Text;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text.RegularExpressions;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

internal enum RunState
{
    Stopped,
    Starting,
    Running,
    Failed
}

internal static class Program
{
    const string MutexName = "Local\\DrivebayTray";
    const string ActivateName = "Local\\DrivebayTrayActivate";
    const string StopName = "Local\\DrivebayTrayStop";
    const string QuitName = "Local\\DrivebayTrayQuit";

    static Mutex mutex;
    static bool ownsMutex;
    static NotifyIcon notifyIcon;
    static Form sink;
    static Icon appIcon;
    static Icon warnIcon;
    static Process serverProcess;
    static RunState state = RunState.Stopped;
    static bool userStopped;
    static bool quitting;
    static bool openWhenReady;
    static bool announceNextUp;
    static int probeRunning;
    static ToolStripMenuItem startItem;
    static ToolStripMenuItem stopItem;
    static ToolStripMenuItem restartItem;
    static ToolStripMenuItem loginStartupItem;
    static ToolStripMenuItem serviceStartupItem;
    static ToolStripMenuItem phoneItem;
    static ToolStripMenuItem remoteKillItem;
    static ToolStripMenuItem updateAvailableItem;
    static bool remoteSessionShown;
    static bool updateBalloonShown;
    static int applyRunning;
    static PhoneForm phoneForm;

    [STAThread]
    static void Main(string[] args)
    {
        bool background = HasArg(args, "--background");
        bool stop = HasArg(args, "--stop");
        bool quit = HasArg(args, "--quit");

        EventWaitHandle activateEvent = new EventWaitHandle(false, EventResetMode.AutoReset, ActivateName);
        EventWaitHandle stopEvent = new EventWaitHandle(false, EventResetMode.AutoReset, StopName);
        EventWaitHandle quitEvent = new EventWaitHandle(false, EventResetMode.AutoReset, QuitName);

        mutex = new Mutex(false, MutexName);
        try
        {
            ownsMutex = mutex.WaitOne(0);
        }
        catch (AbandonedMutexException)
        {
            ownsMutex = true;
        }

        JoinNotify.Home = HomeDir;
        JoinNotify.Port = ReadPort;
        if (!ownsMutex && JoinNotify.IsJoinLaunch(args))
        {
            // A Deny, Approve, or Review tap on a join-request notification. Hand it to the running tray.
            JoinNotify.HandleLaunchArgs(args);
            return;
        }

        if (!ownsMutex)
        {
            try
            {
                if (quit) Signal(QuitName);
                else if (stop) Signal(StopName);
                else Signal(ActivateName);
            }
            catch (WaitHandleCannotBeOpenedException)
            {
            }
            if (quit) WaitForTrayExit();
            if (stop || quit) StopServerProcess();
            return;
        }

        // --stop and --quit must not become a new tray icon when none is running.
        if (stop || quit)
        {
            StopServerProcess();
            ReleaseMutex();
            return;
        }

        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);

        sink = new Form();
        sink.ShowInTaskbar = false;
        sink.FormBorderStyle = FormBorderStyle.FixedToolWindow;
        IntPtr handle = sink.Handle;
        if (handle == IntPtr.Zero) return;

        appIcon = LoadAppIcon();
        warnIcon = (Icon)SystemIcons.Warning.Clone();
        notifyIcon = new NotifyIcon();
        notifyIcon.Icon = appIcon;
        notifyIcon.Visible = true;
        notifyIcon.Text = Tip("Drivebay");
        notifyIcon.MouseDoubleClick += delegate(object sender, MouseEventArgs e)
        {
            if (e.Button == MouseButtons.Left) OpenDrivebay();
        };
        JoinNotify.Log = Log;
        JoinNotify.Review = delegate { OpenDrivebay(); };
        if (JoinNotify.IsJoinLaunch(args)) JoinNotify.HandleLaunchArgs(args);
        PhoneMount.TrayLog = Log;
        PhoneMount.UiThread = sink;
        PhoneMount.Notify = delegate(string title, string text)
        {
            try
            {
                sink.BeginInvoke((MethodInvoker)delegate
                {
                    notifyIcon.BalloonTipTitle = title;
                    notifyIcon.BalloonTipText = text;
                    notifyIcon.ShowBalloonTip(8000);
                });
            }
            catch
            {
            }
        };
        PhoneMount.Init();
        PhoneMount.StatusChanged += delegate { RefreshPhoneItem(); };
        notifyIcon.ContextMenuStrip = BuildMenu();

        Thread waiter = new Thread(delegate()
        {
            WaitHandle[] handles = new WaitHandle[] { activateEvent, stopEvent, quitEvent };
            while (!quitting)
            {
                int which;
                try
                {
                    which = WaitHandle.WaitAny(handles);
                }
                catch
                {
                    return;
                }
                try
                {
                    sink.BeginInvoke((MethodInvoker)delegate
                    {
                        if (which == 0) OpenDrivebay();
                        else if (which == 1) StopServer();
                        else Quit();
                    });
                }
                catch
                {
                    return;
                }
            }
        });
        waiter.IsBackground = true;
        waiter.Start();

        System.Windows.Forms.Timer timer = new System.Windows.Forms.Timer();
        timer.Interval = 2000;
        timer.Tick += delegate { Tick(); PhoneMount.Tick(); JoinNotify.Tick(); RefreshRemoteDesktop(); };
        timer.Start();

        openWhenReady = !background;
        StartServer(true);
        Thread updateThread = new Thread(delegate()
        {
            Thread.Sleep(4000);
            try
            {
                sink.BeginInvoke((MethodInvoker)delegate { CheckForUpdates(false); });
            }
            catch
            {
            }
        });
        updateThread.IsBackground = true;
        updateThread.Start();
        RemoteDesktopHelper.Start();
        Application.Run();
        RemoteDesktopHelper.Stop();
    }

    static bool HasArg(string[] args, string name)
    {
        if (args == null) return false;
        for (int i = 0; i < args.Length; i++)
        {
            if (string.Equals(args[i], name, StringComparison.OrdinalIgnoreCase)) return true;
        }
        return false;
    }

    static void Signal(string name)
    {
        EventWaitHandle handle = EventWaitHandle.OpenExisting(name);
        try
        {
            handle.Set();
        }
        finally
        {
            handle.Close();
        }
    }

    static void WaitForTrayExit()
    {
        using (Mutex wait = new Mutex(false, MutexName))
        {
            try
            {
                if (wait.WaitOne(8000)) wait.ReleaseMutex();
            }
            catch (AbandonedMutexException)
            {
                try { wait.ReleaseMutex(); } catch { }
            }
        }
    }

    static ContextMenuStrip BuildMenu()
    {
        ContextMenuStrip menu = new ContextMenuStrip();
        ToolStripMenuItem openItem = new ToolStripMenuItem("Open settings");
        openItem.Click += delegate { OpenDrivebay(); };
        ToolStripMenuItem copyItem = new ToolStripMenuItem("Copy address");
        copyItem.Click += delegate { CopyAddress(); };
        startItem = new ToolStripMenuItem("Start server");
        startItem.Click += delegate
        {
            openWhenReady = true;
            StartServer(true);
        };
        stopItem = new ToolStripMenuItem("Stop server");
        stopItem.Click += delegate { StopServer(); };
        restartItem = new ToolStripMenuItem("Restart server");
        restartItem.Click += delegate { RestartServer(); };
        phoneItem = new ToolStripMenuItem("Connect my phone...");
        phoneItem.Click += delegate { OpenPhoneForm(); };
        remoteKillItem = new ToolStripMenuItem("End remote session");
        remoteKillItem.Visible = false;
        remoteKillItem.Click += delegate { KillRemoteDesktop(); };
        ToolStripMenuItem logsItem = new ToolStripMenuItem("Open logs folder");
        logsItem.Click += delegate { OpenLogs(); };
        loginStartupItem = new ToolStripMenuItem("Start when I sign in");
        loginStartupItem.Click += delegate { ToggleStartup("login"); };
        serviceStartupItem = new ToolStripMenuItem("Start with Windows (service)");
        serviceStartupItem.Click += delegate { ToggleStartup("service"); };
        ToolStripMenuItem resetItem = new ToolStripMenuItem("Reset password");
        resetItem.Click += delegate { ResetPassword(); };
        ToolStripMenuItem quitItem = new ToolStripMenuItem("Quit");
        quitItem.Click += delegate { Quit(); };

        menu.Items.Add(openItem);
        menu.Items.Add(copyItem);
        menu.Items.Add(new ToolStripSeparator());
        menu.Items.Add(startItem);
        menu.Items.Add(stopItem);
        menu.Items.Add(restartItem);
        menu.Items.Add(new ToolStripSeparator());
        menu.Items.Add(phoneItem);
        menu.Items.Add(remoteKillItem);
        menu.Items.Add(new ToolStripSeparator());
        updateAvailableItem = new ToolStripMenuItem("Update available");
        updateAvailableItem.Visible = false;
        updateAvailableItem.Click += delegate { ApplyUpdate(); };
        ToolStripMenuItem updateItem = new ToolStripMenuItem("Check for updates");
        updateItem.Click += delegate { CheckForUpdates(true); };
        menu.Items.Add(logsItem);
        menu.Items.Add(loginStartupItem);
        menu.Items.Add(serviceStartupItem);
        menu.Items.Add(updateAvailableItem);
        menu.Items.Add(updateItem);
        menu.Items.Add(new ToolStripSeparator());
        menu.Items.Add(resetItem);
        menu.Items.Add(quitItem);
        menu.Opening += delegate
        {
            RefreshStartupItems();
            RefreshMenu();
            RefreshPhoneItem();
            RefreshUpdateItem();
        };
        RefreshMenu();
        RefreshPhoneItem();
        return menu;
    }

    static void RefreshPhoneItem()
    {
        if (phoneItem == null) return;
        if (PhoneMount.Status == PhoneStatus.Off) phoneItem.Text = "Connect my phone...";
        else phoneItem.Text = "My phone: " + PhoneMountLogic.StatusText(PhoneMount.Status);
    }

    static void OpenPhoneForm()
    {
        if (phoneForm != null && !phoneForm.IsDisposed)
        {
            phoneForm.Activate();
            return;
        }
        phoneForm = new PhoneForm(appIcon);
        phoneForm.Show();
        phoneForm.Activate();
    }

    static string ExePath()
    {
        return typeof(Program).Assembly.Location;
    }

    static string InstallDir()
    {
        return Path.GetDirectoryName(ExePath());
    }

    static string HomeDir()
    {
        return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Drivebay");
    }

    static string StartupCommand()
    {
        return "\"" + ExePath() + "\" --background";
    }

    static void ReleaseMutex()
    {
        if (ownsMutex && mutex != null)
        {
            try { mutex.ReleaseMutex(); } catch { }
            ownsMutex = false;
        }
    }

    static bool ReadStartWithWindows()
    {
        return ReadLoginStartup();
    }

    static bool ReadLoginStartup()
    {
        try
        {
            using (RegistryKey key = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Run", false))
            {
                if (key == null) return false;
                object value = key.GetValue("Drivebay");
                return value != null && value.ToString().Length > 0;
            }
        }
        catch
        {
            return false;
        }
    }

    static void SetStartWithWindows(bool enabled)
    {
        SetLoginStartup(enabled);
    }

    static void SetLoginStartup(bool enabled)
    {
        try
        {
            using (RegistryKey key = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Run", true))
            {
                if (key == null) return;
                if (enabled) key.SetValue("Drivebay", StartupCommand());
                else key.DeleteValue("Drivebay", false);
            }
        }
        catch (Exception ex)
        {
            Log("Could not update Start when I sign in: " + ex.Message);
        }
    }

    static string ServiceState()
    {
        try
        {
            ProcessStartInfo info = new ProcessStartInfo();
            info.FileName = "sc.exe";
            info.Arguments = "query Drivebay";
            info.CreateNoWindow = true;
            info.UseShellExecute = false;
            info.RedirectStandardOutput = true;
            info.RedirectStandardError = true;
            Process process = Process.Start(info);
            if (process == null) return "absent";
            string output = process.StandardOutput.ReadToEnd() + process.StandardError.ReadToEnd();
            process.WaitForExit(3000);
            if (output.IndexOf("does not exist", StringComparison.OrdinalIgnoreCase) >= 0) return "absent";
            if (System.Text.RegularExpressions.Regex.IsMatch(output, @"STATE\s*:\s*\d+\s+RUNNING")) return "running";
            if (System.Text.RegularExpressions.Regex.IsMatch(output, @"STATE\s*:\s*\d+\s+START_PENDING")) return "starting";
            if (System.Text.RegularExpressions.Regex.IsMatch(output, @"STATE\s*:\s*\d+\s+CONTINUE_PENDING")) return "starting";
            if (System.Text.RegularExpressions.Regex.IsMatch(output, @"STATE\s*:\s*\d+\s+STOP_PENDING")) return "stopping";
            if (System.Text.RegularExpressions.Regex.IsMatch(output, @"STATE\s*:\s*\d+\s+STOPPED")) return "stopped";
            if (output.IndexOf("1060") >= 0) return "absent";
            return "absent";
        }
        catch
        {
            return "absent";
        }
    }

    static bool ServiceManaged()
    {
        return ServiceState() != "absent";
    }

    static int RunStartupHelper(string mode)
    {
        string script = Path.Combine(InstallDir(), "windows", "set-startup.ps1");
        if (!File.Exists(script))
        {
            Log("The Drivebay startup helper is missing.");
            return 1;
        }
        try
        {
            ProcessStartInfo info = new ProcessStartInfo();
            info.FileName = "powershell.exe";
            info.Arguments = "-NoProfile -ExecutionPolicy Bypass -File \"" + script + "\" -Mode " + mode + " -HomeDir \"" + HomeDir() + "\" -InstallDir \"" + InstallDir() + "\"";
            info.CreateNoWindow = true;
            info.UseShellExecute = false;
            Process process = Process.Start(info);
            if (process == null) return 1;
            process.WaitForExit(180000);
            return process.HasExited ? process.ExitCode : 1;
        }
        catch (Exception ex)
        {
            Log("Could not run the startup helper: " + ex.Message);
            return 1;
        }
    }

    static void ToggleStartup(string which)
    {
        string service = ServiceState();
        bool login = ReadLoginStartup();
        string current = service != "absent" ? "service" : (login ? "login" : "off");
        string next = current == which ? "off" : which;
        if (next == "login" && current != "service")
        {
            SetLoginStartup(true);
        }
        else
        {
            int code = RunStartupHelper(next);
            if (code == 1223)
            {
                Log("The administrator prompt was cancelled. The startup setting was not changed.");
            }
            else if (next == "login" && ServiceState() == "absent")
            {
                SetLoginStartup(true);
            }
            else if (next == "off" && ServiceState() == "absent")
            {
                SetLoginStartup(false);
            }
        }
        RefreshStartupItems();
        RefreshMenu();
    }

    static void RefreshStartupItems()
    {
        if (loginStartupItem == null || serviceStartupItem == null) return;
        string service = ServiceState();
        bool login = ReadLoginStartup();
        loginStartupItem.Checked = login && service == "absent";
        serviceStartupItem.Checked = service != "absent";
    }

    static bool ControlService(string action)
    {
        int code = RunStartupHelper(action + "-service");
        if (code == 0) return true;
        Log("Could not " + action + " the Drivebay service.");
        return false;
    }

    static int ReadPort()
    {
        try
        {
            string text = File.ReadAllText(Path.Combine(HomeDir(), "drivebay.port")).Trim();
            int port = int.Parse(text);
            if (port >= 1024 && port <= 65535) return port;
        }
        catch
        {
        }
        try
        {
            string config = File.ReadAllText(Path.Combine(HomeDir(), "config.json"));
            Match match = Regex.Match(config, "\"port\"\\s*:\\s*(\\d+)");
            if (match.Success)
            {
                int port = int.Parse(match.Groups[1].Value);
                if (port >= 1024 && port <= 65535) return port;
            }
        }
        catch
        {
        }
        return 42013;
    }

    static string ReadMode()
    {
        try
        {
            string config = File.ReadAllText(Path.Combine(HomeDir(), "config.json"));
            Match match = Regex.Match(config, "\"mode\"\\s*:\\s*\"(tailscale|regular)\"");
            if (match.Success) return match.Groups[1].Value;
        }
        catch
        {
        }
        return "regular";
    }

    static string ShareAddress()
    {
        int port = ReadPort();
        string mode = ReadMode();
        if (mode == "tailscale")
        {
            string ts = TailscaleIPv4();
            if (ts == null) ts = FirstAddress(true);
            if (ts != null) return "http://" + ts + ":" + port + "/";
        }
        string lan = FirstAddress(false);
        if (lan != null) return "http://" + lan + ":" + port + "/";
        return "http://127.0.0.1:" + port + "/";
    }

    static string TailscaleIPv4()
    {
        string[] roots = new string[] {
            Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles),
            Environment.GetFolderPath(Environment.SpecialFolder.ProgramFilesX86)
        };
        for (int i = 0; i < roots.Length; i++)
        {
            if (string.IsNullOrEmpty(roots[i])) continue;
            string exe = Path.Combine(roots[i], "Tailscale", "tailscale.exe");
            if (!File.Exists(exe)) continue;
            try
            {
                ProcessStartInfo info = new ProcessStartInfo();
                info.FileName = exe;
                info.Arguments = "ip -4";
                info.CreateNoWindow = true;
                info.UseShellExecute = false;
                info.RedirectStandardOutput = true;
                Process process = Process.Start(info);
                if (process == null) continue;
                if (!process.WaitForExit(2000))
                {
                    try { process.Kill(); } catch { }
                    continue;
                }
                string output = process.StandardOutput.ReadToEnd();
                string[] lines = output.Split(new char[] { '\r', '\n' });
                for (int n = 0; n < lines.Length; n++)
                {
                    string ip = lines[n].Trim();
                    if (IsIPv4(ip)) return ip;
                }
            }
            catch
            {
            }
        }
        return null;
    }

    static string FirstAddress(bool tailscaleRange)
    {
        try
        {
            NetworkInterface[] interfaces = NetworkInterface.GetAllNetworkInterfaces();
            for (int i = 0; i < interfaces.Length; i++)
            {
                NetworkInterface ni = interfaces[i];
                if (ni.OperationalStatus != OperationalStatus.Up) continue;
                if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                foreach (UnicastIPAddressInformation addr in ni.GetIPProperties().UnicastAddresses)
                {
                    if (addr.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                    string ip = addr.Address.ToString();
                    if (tailscaleRange)
                    {
                        if (IsTailscale(ip)) return ip;
                    }
                    else if (IsPrivateLan(ip))
                    {
                        return ip;
                    }
                }
            }
        }
        catch
        {
        }
        return null;
    }

    static bool IsIPv4(string ip)
    {
        IPAddress parsed;
        return IPAddress.TryParse(ip, out parsed) && parsed.AddressFamily == AddressFamily.InterNetwork;
    }

    static bool IsTailscale(string ip)
    {
        string[] parts = ip.Split('.');
        if (parts.Length != 4) return false;
        int a;
        int b;
        if (!int.TryParse(parts[0], out a) || !int.TryParse(parts[1], out b)) return false;
        return a == 100 && b >= 64 && b <= 127;
    }

    static bool IsPrivateLan(string ip)
    {
        if (IsTailscale(ip)) return false;
        string[] parts = ip.Split('.');
        if (parts.Length != 4) return false;
        int a;
        int b;
        if (!int.TryParse(parts[0], out a) || !int.TryParse(parts[1], out b)) return false;
        if (a == 10) return true;
        if (a == 192 && b == 168) return true;
        if (a == 172 && b >= 16 && b <= 31) return true;
        return false;
    }

    static string ReadUpdateField(string raw, string name)
    {
        Match match = Regex.Match(raw, "\"" + name + "\"\\s*:\\s*\"([^\"]*)\"");
        if (!match.Success) return "";
        return match.Groups[1].Value.Replace("\\/", "/");
    }

    static void ReadUpdateStatus(out string action, out string message, out string url, out string downloadUrl)
    {
        action = "";
        message = "";
        url = "https://github.com/Mesa-and-Moon-Studios-LLC/drivebay-pinokio/releases/latest";
        downloadUrl = "";
        string raw = File.ReadAllText(Path.Combine(HomeDir(), "update-status.json"));
        Match actionMatch = Regex.Match(raw, "\"action\"\\s*:\\s*\"(required|optional|none)\"");
        if (actionMatch.Success) action = actionMatch.Groups[1].Value;
        message = ReadUpdateField(raw, "message");
        string found = ReadUpdateField(raw, "url");
        if (found.Length > 0) url = found;
        downloadUrl = ReadUpdateField(raw, "downloadUrl");
    }

    static void RefreshUpdateItem()
    {
        if (updateAvailableItem == null) return;
        string action = "";
        try
        {
            string ignoredMessage;
            string ignoredUrl;
            string ignoredDownload;
            ReadUpdateStatus(out action, out ignoredMessage, out ignoredUrl, out ignoredDownload);
        }
        catch
        {
            action = "";
        }
        updateAvailableItem.Visible = action == "required" || action == "optional";
    }

    static void ShowUpdateBalloon(string text)
    {
        if (notifyIcon == null) return;
        notifyIcon.BalloonTipTitle = "Drivebay";
        notifyIcon.BalloonTipText = text;
        notifyIcon.ShowBalloonTip(8000);
    }

    static void OpenReleasePage(string url)
    {
        try { Process.Start(url); }
        catch { }
    }

    static void ApplyUpdate()
    {
        if (Interlocked.CompareExchange(ref applyRunning, 1, 0) != 0) return;
        ShowUpdateBalloon("Downloading the update. Drivebay will restart when it finishes.");
        Thread thread = new Thread(delegate()
        {
            try
            {
                string node = Path.Combine(InstallDir(), "runtime", "node.exe");
                string script = Path.Combine(InstallDir(), "update-apply.mjs");
                if (!File.Exists(node) || !File.Exists(script))
                {
                    OpenReleasePage("https://github.com/Mesa-and-Moon-Studios-LLC/drivebay-pinokio/releases/latest");
                    return;
                }
                ProcessStartInfo info = new ProcessStartInfo();
                info.FileName = node;
                info.Arguments = "\"" + script + "\"";
                info.UseShellExecute = false;
                info.CreateNoWindow = true;
                info.EnvironmentVariables["DRIVEBAY_HOME"] = HomeDir();
                info.EnvironmentVariables["DRIVEBAY_PROGRAM"] = InstallDir();
                info.EnvironmentVariables["DRIVEBAY_VERSION_FILE"] = Path.Combine(InstallDir(), "VERSION.txt");
                info.EnvironmentVariables["DRIVEBAY_UPDATE_FORCE"] = "1";
                Process process = Process.Start(info);
                if (process != null) process.WaitForExit(10 * 60 * 1000);
            }
            catch
            {
            }
            finally
            {
                Interlocked.Exchange(ref applyRunning, 0);
            }
        });
        thread.IsBackground = false;
        thread.Start();
    }

    static void CheckForUpdates(bool interactive)
    {
        string node = Path.Combine(InstallDir(), "runtime", "node.exe");
        string script = Path.Combine(InstallDir(), "update-policy.mjs");
        if (File.Exists(node) && File.Exists(script))
        {
            try
            {
                ProcessStartInfo info = new ProcessStartInfo();
                info.FileName = node;
                info.Arguments = "\"" + script + "\"";
                info.UseShellExecute = false;
                info.CreateNoWindow = true;
                info.EnvironmentVariables["DRIVEBAY_HOME"] = HomeDir();
                info.EnvironmentVariables["DRIVEBAY_VERSION_FILE"] = Path.Combine(InstallDir(), "VERSION.txt");
                if (interactive) info.EnvironmentVariables["DRIVEBAY_UPDATE_FORCE"] = "1";
                Process process = Process.Start(info);
                if (!process.WaitForExit(20000)) process.Kill();
            }
            catch
            {
                if (interactive) MessageBox.Show("Drivebay could not reach GitHub. It will keep running.", "Drivebay");
                return;
            }
        }
        string action = "";
        string message = "";
        string url = "";
        string downloadUrl = "";
        try
        {
            ReadUpdateStatus(out action, out message, out url, out downloadUrl);
        }
        catch
        {
            if (interactive) MessageBox.Show("Drivebay could not reach GitHub. It will keep running.", "Drivebay");
            return;
        }
        RefreshUpdateItem();
        if (action == "required")
        {
            DialogResult result = MessageBox.Show(
                message.Length == 0 ? "This version of Drivebay is out of date. Install the latest release to keep using it." : message,
                "Drivebay update required",
                MessageBoxButtons.OK);
            if (result == DialogResult.OK)
            {
                if (downloadUrl.Length > 0) ApplyUpdate();
                else OpenReleasePage(url);
            }
            return;
        }
        if (action == "optional" && interactive)
        {
            DialogResult result = MessageBox.Show(
                "Update available. Drivebay will download and install it.",
                "Drivebay",
                MessageBoxButtons.OKCancel);
            if (result == DialogResult.OK)
            {
                if (downloadUrl.Length > 0) ApplyUpdate();
                else OpenReleasePage(url);
            }
            return;
        }
        if (action == "optional")
        {
            if (!updateBalloonShown)
            {
                updateBalloonShown = true;
                ShowUpdateBalloon("Update available");
            }
            return;
        }
        if (interactive)
        {
            MessageBox.Show("Drivebay is up to date.", "Drivebay");
        }
    }

    static void CopyAddress()
    {
        string address = ShareAddress();
        try
        {
            Clipboard.SetText(address);
            notifyIcon.BalloonTipTitle = "Drivebay";
            notifyIcon.BalloonTipText = "Copied " + address;
            notifyIcon.ShowBalloonTip(3000);
        }
        catch (Exception ex)
        {
            Log("Could not copy the address: " + ex.Message);
        }
    }

    static void OpenDrivebay()
    {
        openWhenReady = true;
        if (Probe(ReadPort()))
        {
            openWhenReady = false;
            SetState(RunState.Running, ReadPort());
            OpenLocal();
            return;
        }
        StartServer(true);
    }

    static void OpenLocal()
    {
        string url = "http://127.0.0.1:" + ReadPort() + "/settings";
        try
        {
            Process.Start(url);
        }
        catch (Exception ex)
        {
            Log("Could not open the browser: " + ex.Message);
        }
    }

    static void ResetPassword()
    {
        string first = "";
        string second = "";
        try
        {
            using (Form form = new Form())
            {
                form.Text = "Reset Drivebay password";
                form.FormBorderStyle = FormBorderStyle.FixedDialog;
                form.StartPosition = FormStartPosition.CenterScreen;
                form.MinimizeBox = false;
                form.MaximizeBox = false;
                form.ShowInTaskbar = true;
                form.ClientSize = new Size(400, 210);
                Label help = new Label();
                help.Text = "This resets the password on this PC only. Type the new password twice. Other devices must sign in again. A phone cannot reset it.";
                help.Left = 12;
                help.Top = 12;
                help.Width = 376;
                help.Height = 48;
                TextBox firstBox = new TextBox();
                firstBox.PasswordChar = '*';
                firstBox.Left = 12;
                firstBox.Top = 68;
                firstBox.Width = 376;
                TextBox secondBox = new TextBox();
                secondBox.PasswordChar = '*';
                secondBox.Left = 12;
                secondBox.Top = 100;
                secondBox.Width = 376;
                Button ok = new Button();
                ok.Text = "Reset password";
                ok.DialogResult = DialogResult.OK;
                ok.Left = 196;
                ok.Top = 140;
                ok.Width = 110;
                Button cancel = new Button();
                cancel.Text = "Cancel";
                cancel.DialogResult = DialogResult.Cancel;
                cancel.Left = 312;
                cancel.Top = 140;
                form.Controls.Add(help);
                form.Controls.Add(firstBox);
                form.Controls.Add(secondBox);
                form.Controls.Add(ok);
                form.Controls.Add(cancel);
                form.AcceptButton = ok;
                form.CancelButton = cancel;
                DialogResult result = form.ShowDialog();
                if (result != DialogResult.OK)
                {
                    firstBox.Text = "";
                    secondBox.Text = "";
                    return;
                }
                first = firstBox.Text;
                second = secondBox.Text;
                firstBox.Text = "";
                secondBox.Text = "";
            }
            if (first != second)
            {
                MessageBox.Show("Those passwords do not match.", "Drivebay");
                return;
            }
            if (first.Length < 8)
            {
                MessageBox.Show("Use at least 8 characters.", "Drivebay");
                return;
            }
            string node = Path.Combine(InstallDir(), "runtime", "node.exe");
            string launcher = Path.Combine(InstallDir(), "launcher.mjs");
            if (!File.Exists(node) || !File.Exists(launcher))
            {
                MessageBox.Show("Drivebay's reset program is missing. Update Drivebay on this PC.", "Drivebay");
                return;
            }
            bool wasRunning = state == RunState.Running || state == RunState.Starting || Probe(ReadPort());
            userStopped = true;
            StopServerProcess();
            ProcessStartInfo info = new ProcessStartInfo();
            info.FileName = node;
            info.Arguments = "\"" + launcher + "\" reset-password --stdin";
            info.WorkingDirectory = InstallDir();
            info.CreateNoWindow = true;
            info.UseShellExecute = false;
            info.RedirectStandardInput = true;
            info.RedirectStandardOutput = true;
            info.RedirectStandardError = true;
            info.StandardOutputEncoding = Encoding.UTF8;
            info.StandardErrorEncoding = Encoding.UTF8;
            info.EnvironmentVariables["DRIVEBAY_HOME"] = HomeDir();
            Process process = Process.Start(info);
            if (process == null)
            {
                MessageBox.Show("Password reset failed.", "Drivebay");
                return;
            }
            process.StandardInput.WriteLine(first);
            process.StandardInput.Close();
            string error = process.StandardError.ReadToEnd();
            process.StandardOutput.ReadToEnd();
            process.WaitForExit(120000);
            if (process.ExitCode == 0)
            {
                MessageBox.Show("Password updated. Sign in again on every device. Settings, drives, and API tokens were kept.", "Drivebay");
            }
            else if (error.Length > 0 && error.Length < 240)
            {
                MessageBox.Show(error.Trim(), "Drivebay");
            }
            else
            {
                MessageBox.Show("Password reset failed.", "Drivebay");
            }
            userStopped = false;
            if (wasRunning) StartServer(false);
        }
        catch (Exception ex)
        {
            Log("Password reset failed.");
            MessageBox.Show("Password reset failed.", "Drivebay");
        }
        finally
        {
            first = "";
            second = "";
        }
    }

    static void OpenLogs()
    {
        try
        {
            Directory.CreateDirectory(HomeDir());
            Process.Start(HomeDir());
        }
        catch (Exception ex)
        {
            Log("Could not open the logs folder: " + ex.Message);
        }
    }

    static bool ServerAlive()
    {
        try
        {
            return serverProcess != null && !serverProcess.HasExited;
        }
        catch
        {
            return false;
        }
    }

    static void StartServer(bool announce)
    {
        if (quitting) return;
        if (Probe(ReadPort()))
        {
            bool wasDown = state != RunState.Running;
            SetState(RunState.Running, ReadPort());
            if (announce && wasDown) ShowRunningBalloon(ReadPort());
            if (openWhenReady)
            {
                openWhenReady = false;
                OpenLocal();
            }
            return;
        }
        string service = ServiceState();
        if (service == "running" || service == "starting")
        {
            SetState(RunState.Starting, ReadPort());
            return;
        }
        if (service == "stopped" || service == "stopping")
        {
            userStopped = false;
            announceNextUp = announce;
            SetState(RunState.Starting, ReadPort());
            Log("Starting the Drivebay Windows service.");
            ControlService("start");
            return;
        }
        if (ServerAlive()) return;
        userStopped = false;
        announceNextUp = announce;
        string node = Path.Combine(InstallDir(), "runtime", "node.exe");
        string launcher = Path.Combine(InstallDir(), "launcher.mjs");
        if (!File.Exists(node) || !File.Exists(launcher))
        {
            SetState(RunState.Failed, ReadPort());
            notifyIcon.Text = Tip("Drivebay - runtime is missing");
            Log("Bundled runtime is missing.");
            return;
        }
        try
        {
            ProcessStartInfo info = new ProcessStartInfo();
            info.FileName = node;
            info.Arguments = "\"" + launcher + "\"";
            info.WorkingDirectory = InstallDir();
            info.CreateNoWindow = true;
            info.UseShellExecute = false;
            info.EnvironmentVariables["DRIVEBAY_NO_BROWSER"] = "1";
            info.EnvironmentVariables["DRIVEBAY_HOME"] = HomeDir();
            serverProcess = Process.Start(info);
            if (serverProcess != null)
            {
                serverProcess.EnableRaisingEvents = true;
                serverProcess.Exited += delegate
                {
                    int exitCode = 0;
                    try
                    {
                        exitCode = serverProcess != null ? serverProcess.ExitCode : 0;
                    }
                    catch
                    {
                    }
                    try
                    {
                        sink.BeginInvoke((MethodInvoker)delegate { OnServerExited(exitCode); });
                    }
                    catch
                    {
                    }
                };
            }
            SetState(RunState.Starting, ReadPort());
            Log("Tray started the Drivebay server.");
        }
        catch (Exception ex)
        {
            SetState(RunState.Failed, ReadPort());
            Log("Could not start Drivebay: " + ex.Message);
        }
    }

    static int crashCount;
    static DateTime crashWindowStart = DateTime.MinValue;

    // If the server (launcher) dies on its own with an error code, start it again.
    static void RestartAfterCrash()
    {
        DateTime now = DateTime.UtcNow;
        if ((now - crashWindowStart).TotalMinutes > 10)
        {
            crashWindowStart = now;
            crashCount = 0;
        }
        crashCount++;
        if (crashCount > 5)
        {
            Log("Drivebay server keeps stopping. Not restarting it again.");
            return;
        }
        int delay = Math.Min(15000, 2000 * crashCount);
        Log("Restarting the Drivebay server in " + (delay / 1000) + " seconds.");
        System.Windows.Forms.Timer retry = new System.Windows.Forms.Timer();
        retry.Interval = delay;
        retry.Tick += delegate
        {
            retry.Stop();
            retry.Dispose();
            if (quitting || userStopped || ServerAlive()) return;
            StartServer(false);
        };
        retry.Start();
    }

    static void OnServerExited(int exitCode)
    {
        serverProcess = null;
        if (quitting) return;
        int port = ReadPort();
        if (userStopped)
        {
            SetState(RunState.Stopped, port);
            return;
        }
        if (Probe(port))
        {
            SetState(RunState.Running, port);
            return;
        }
        SetState(RunState.Failed, port);
        Log("Drivebay server stopped unexpectedly.");
        if (ServiceManaged()) return;
        if (exitCode != 0) RestartAfterCrash();
    }

    static void StopServer()
    {
        userStopped = true;
        announceNextUp = false;
        openWhenReady = false;
        if (ServiceManaged())
        {
            Log("Stopping the Drivebay Windows service.");
            ControlService("stop");
            int servicePort = ReadPort();
            if (!Probe(servicePort)) SetState(RunState.Stopped, servicePort);
            return;
        }
        StopServerProcess();
        int port = ReadPort();
        if (!Probe(port)) SetState(RunState.Stopped, port);
        Log("Tray stopped the Drivebay server.");
    }

    static void StopServerProcess()
    {
        string node = Path.Combine(InstallDir(), "runtime", "node.exe");
        string launcher = Path.Combine(InstallDir(), "launcher.mjs");
        if (File.Exists(node) && File.Exists(launcher))
        {
            try
            {
                ProcessStartInfo info = new ProcessStartInfo();
                info.FileName = node;
                info.Arguments = "\"" + launcher + "\" --stop";
                info.WorkingDirectory = InstallDir();
                info.CreateNoWindow = true;
                info.UseShellExecute = false;
                Process process = Process.Start(info);
                if (process != null) process.WaitForExit(8000);
            }
            catch
            {
            }
        }
        try
        {
            if (serverProcess != null && !serverProcess.HasExited) serverProcess.Kill();
        }
        catch
        {
        }
    }

    static void RestartServer()
    {
        if (ServiceManaged())
        {
            userStopped = false;
            openWhenReady = false;
            announceNextUp = true;
            SetState(RunState.Starting, ReadPort());
            Log("Restarting the Drivebay Windows service.");
            ControlService("restart");
            return;
        }
        StopServer();
        userStopped = false;
        openWhenReady = false;
        StartServer(true);
    }

    static void Quit()
    {
        if (quitting) return;
        quitting = true;
        userStopped = true;
        if (!ServiceManaged()) StopServerProcess();
        if (notifyIcon != null)
        {
            notifyIcon.Visible = false;
            notifyIcon.Dispose();
        }
        ReleaseMutex();
        Application.Exit();
    }

    static void Tick()
    {
        if (quitting) return;
        if (Interlocked.CompareExchange(ref probeRunning, 1, 0) != 0) return;
        int port = ReadPort();
        ThreadPool.QueueUserWorkItem(delegate
        {
            bool up = Probe(port);
            try
            {
                sink.BeginInvoke((MethodInvoker)delegate
                {
                    probeRunning = 0;
                    ApplyProbe(up, port);
                });
            }
            catch
            {
                probeRunning = 0;
            }
        });
    }

    static void ApplyProbe(bool up, int port)
    {
        if (quitting) return;
        if (up)
        {
            bool became = state != RunState.Running;
            SetState(RunState.Running, port);
            if (became && announceNextUp)
            {
                announceNextUp = false;
                ShowRunningBalloon(port);
            }
            if (openWhenReady)
            {
                openWhenReady = false;
                OpenLocal();
            }
            return;
        }
        if (ServiceManaged())
        {
            string service = ServiceState();
            if (service == "starting") SetState(RunState.Starting, port);
            else if (userStopped || service == "stopped") SetState(RunState.Stopped, port);
            else if (state == RunState.Running) SetState(RunState.Failed, port);
            return;
        }
        if (state == RunState.Running && !userStopped && !ServerAlive())
        {
            SetState(RunState.Failed, port);
            StartServer(false);
        }
    }

    static bool Probe(int port)
    {
        try
        {
            HttpWebRequest request = (HttpWebRequest)WebRequest.Create("http://127.0.0.1:" + port + "/login");
            request.Timeout = 1500;
            request.Proxy = null;
            request.AllowAutoRedirect = false;
            using (HttpWebResponse response = (HttpWebResponse)request.GetResponse())
            {
                int code = (int)response.StatusCode;
                return code >= 200 && code < 500;
            }
        }
        catch (WebException ex)
        {
            if (ex.Response != null)
            {
                int code = (int)((HttpWebResponse)ex.Response).StatusCode;
                ex.Response.Close();
                return code >= 200 && code < 500;
            }
            return false;
        }
        catch
        {
            return false;
        }
    }

    static string RemoteStatusPath()
    {
        return Path.Combine(Path.Combine(HomeDir(), "data"), "remote-desktop-status.json");
    }

    static string RemoteKillPath()
    {
        return Path.Combine(Path.Combine(HomeDir(), "data"), "remote-desktop-kill");
    }

    static bool RemoteSessionActive()
    {
        try
        {
            string path = RemoteStatusPath();
            if (!File.Exists(path)) return false;
            string text = File.ReadAllText(path);
            return text.IndexOf("\"active\": true") >= 0 || text.IndexOf("\"active\":true") >= 0;
        }
        catch
        {
            return false;
        }
    }

    static void RefreshRemoteDesktop()
    {
        bool active = RemoteSessionActive();
        if (remoteKillItem != null) remoteKillItem.Visible = active;
        if (active)
        {
            notifyIcon.Text = Tip("Drivebay - remote session active");
            if (!remoteSessionShown)
            {
                remoteSessionShown = true;
                notifyIcon.BalloonTipTitle = "Drivebay";
                notifyIcon.BalloonTipText = "Remote session active. Use End remote session to stop it.";
                notifyIcon.ShowBalloonTip(6000);
            }
        }
        else
        {
            remoteSessionShown = false;
        }
    }

    static void KillRemoteDesktop()
    {
        try
        {
            string dir = Path.Combine(HomeDir(), "data");
            Directory.CreateDirectory(dir);
            File.WriteAllText(RemoteKillPath(), DateTime.UtcNow.Ticks.ToString());
        }
        catch
        {
        }
        try
        {
            int port = ReadPort();
            HttpWebRequest request = (HttpWebRequest)WebRequest.Create("http://127.0.0.1:" + port + "/api/remote-desktop/kill");
            request.Method = "POST";
            request.Timeout = 2000;
            request.Proxy = null;
            request.ContentType = "application/json";
            byte[] body = Encoding.UTF8.GetBytes("{}");
            request.ContentLength = body.Length;
            using (Stream stream = request.GetRequestStream()) stream.Write(body, 0, body.Length);
            using (HttpWebResponse response = (HttpWebResponse)request.GetResponse()) { }
        }
        catch
        {
        }
        RefreshRemoteDesktop();
    }

    static void ShowRunningBalloon(int port)
    {
        notifyIcon.BalloonTipTitle = "Drivebay";
        notifyIcon.BalloonTipText = "Drivebay is running on port " + port + ".";
        notifyIcon.ShowBalloonTip(4000);
    }

    static void SetState(RunState next, int port)
    {
        state = next;
        if (next == RunState.Running)
        {
            notifyIcon.Icon = appIcon;
            notifyIcon.Text = Tip(ServiceManaged()
                ? "Drivebay - Windows service on port " + port
                : "Drivebay - running on port " + port);
        }
        else if (next == RunState.Starting)
        {
            notifyIcon.Icon = appIcon;
            notifyIcon.Text = Tip("Drivebay - starting");
        }
        else if (next == RunState.Failed)
        {
            notifyIcon.Icon = warnIcon;
            notifyIcon.Text = Tip("Drivebay - server stopped unexpectedly");
        }
        else
        {
            notifyIcon.Icon = appIcon;
            notifyIcon.Text = Tip("Drivebay - stopped");
        }
        RefreshMenu();
    }

    static void RefreshMenu()
    {
        if (startItem == null) return;
        string service = ServiceState();
        bool managed = service != "absent";
        bool up = state == RunState.Running || state == RunState.Starting;
        startItem.Enabled = managed ? service == "stopped" : (state != RunState.Running && state != RunState.Starting);
        stopItem.Enabled = managed ? (service == "running" || service == "starting") : up;
        restartItem.Enabled = true;
        RefreshStartupItems();
    }

    static string Tip(string text)
    {
        if (text.Length > 63) return text.Substring(0, 63);
        return text;
    }

    static Icon LoadAppIcon()
    {
        try
        {
            Icon icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
            if (icon != null) return icon;
        }
        catch
        {
        }
        string ico = Path.Combine(InstallDir(), "assets", "drivebay.ico");
        try
        {
            if (File.Exists(ico)) return new Icon(ico);
        }
        catch
        {
        }
        return (Icon)SystemIcons.Application.Clone();
    }

    static void Log(string message)
    {
        try
        {
            Directory.CreateDirectory(HomeDir());
            File.AppendAllText(
                Path.Combine(HomeDir(), "drivebay.log"),
                DateTime.Now.ToString("s") + " [tray] " + message + Environment.NewLine);
        }
        catch
        {
        }
    }
}
