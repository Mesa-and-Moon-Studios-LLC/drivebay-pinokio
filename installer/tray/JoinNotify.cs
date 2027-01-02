// Drivebay tray join-request notifications (3.39.3). C# 5, .NET Framework.
// Polls this computer's own join requests on loopback and shows a Windows notification:
// "<device name> is trying to join your network." with Deny, Approve, Review.
// Deny and Approve answer from the notification through the drivebay-join: protocol,
// which starts a short second tray process that hands the answer to the running tray.
using System;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Web.Script.Serialization;
using Microsoft.Win32;

internal static class JoinNotify
{
    public const string Protocol = "drivebay-join";
    public const string AppId = "MesaAndMoon.Drivebay";
    const int PollMs = 4000;

    public static Action<string> Log = delegate { };
    public static Func<int> Port = delegate { return 0; };
    public static Func<string> Home = delegate { return ""; };
    public static Action Review = delegate { };

    static readonly HashSet<string> shown = new HashSet<string>();
    static readonly Dictionary<string, string> names = new Dictionary<string, string>();
    static int polling;
    static int lastPoll;
    static bool started;

    static string CommandFile() { return Path.Combine(Home(), "tray-join-command.txt"); }

    public static bool IsJoinLaunch(string[] args)
    {
        if (args == null) return false;
        foreach (string arg in args)
        {
            if (arg != null && arg.Trim().Trim('"').StartsWith(Protocol + ":", StringComparison.OrdinalIgnoreCase)) return true;
        }
        return false;
    }

    /** Called by a second tray process started from a notification button. */
    public static void HandleLaunchArgs(string[] args)
    {
        foreach (string arg in args)
        {
            if (arg == null) continue;
            string a = arg.Trim().Trim('"');
            if (!a.StartsWith(Protocol + ":", StringComparison.OrdinalIgnoreCase)) continue;
            string rest = a.Substring(Protocol.Length + 1).Trim('/');
            string action = rest;
            string id = "";
            int slash = rest.IndexOf('/');
            if (slash >= 0)
            {
                action = rest.Substring(0, slash);
                id = rest.Substring(slash + 1);
            }
            action = action.ToLowerInvariant();
            if (action != "approve" && action != "deny" && action != "review") return;
            if (action != "review" && !Regex.IsMatch(id, "^[A-Za-z0-9_-]{1,200}$")) return;
            try
            {
                string home = Home();
                Directory.CreateDirectory(home);
                string line = action + " " + id + Environment.NewLine;
                for (int i = 0; i < 10; i++)
                {
                    try
                    {
                        File.AppendAllText(CommandFile(), line, Encoding.UTF8);
                        break;
                    }
                    catch (IOException)
                    {
                        Thread.Sleep(100);
                    }
                }
            }
            catch (Exception ex)
            {
                Log("join command write failed: " + ex.Message);
            }
            return;
        }
    }

    public static void Tick()
    {
        if (!started)
        {
            started = true;
            ThreadPool.QueueUserWorkItem(delegate { RegisterProtocol(); });
        }
        ReadCommands();
        int now = Environment.TickCount;
        if (lastPoll != 0 && unchecked(now - lastPoll) < PollMs && now >= lastPoll) return;
        lastPoll = now == 0 ? 1 : now;
        if (Interlocked.CompareExchange(ref polling, 1, 0) != 0) return;
        ThreadPool.QueueUserWorkItem(delegate
        {
            try { Poll(); }
            catch (Exception ex) { Log("join poll failed: " + ex.Message); }
            finally { Interlocked.Exchange(ref polling, 0); }
        });
    }

    static void ReadCommands()
    {
        string file = CommandFile();
        string[] lines;
        try
        {
            if (!File.Exists(file)) return;
            lines = File.ReadAllLines(file, Encoding.UTF8);
            File.Delete(file);
        }
        catch
        {
            return;
        }
        foreach (string raw in lines)
        {
            string[] parts = (raw ?? "").Trim().Split(' ');
            if (parts.Length < 1 || parts[0].Length == 0) continue;
            string action = parts[0];
            string id = parts.Length > 1 ? parts[1] : "";
            if (action == "review")
            {
                try { Review(); } catch { }
                continue;
            }
            if ((action != "approve" && action != "deny") || id.Length == 0) continue;
            string name;
            lock (names) { name = names.ContainsKey(id) ? names[id] : "That device"; }
            string act = action;
            string reqId = id;
            ThreadPool.QueueUserWorkItem(delegate { Answer(act, reqId, name); });
        }
    }

    static void Answer(string action, string id, string name)
    {
        int port = Port();
        if (port <= 0) return;
        try
        {
            string body = new JavaScriptSerializer().Serialize(new Dictionary<string, string> { { "id", id } });
            string reply = Http("POST", "http://127.0.0.1:" + port + "/api/link/tray/" + action, body);
            if (reply == null)
            {
                ShowResult(id, "That join request is no longer waiting.");
                return;
            }
            ShowResult(id, action == "approve" ? "Approved. " + name + " can now join." : "Denied. " + name + " was not allowed to join.");
            lock (shown) { shown.Remove(id); }
        }
        catch (Exception ex)
        {
            Log("join " + action + " failed: " + ex.Message);
        }
    }

    static void Poll()
    {
        int port = Port();
        if (port <= 0) return;
        string text = Http("GET", "http://127.0.0.1:" + port + "/api/link/tray/pending", null);
        if (text == null) return;
        Dictionary<string, object> root = new JavaScriptSerializer().DeserializeObject(text) as Dictionary<string, object>;
        if (root == null || !root.ContainsKey("pending")) return;
        object[] rows = root["pending"] as object[];
        if (rows == null) return;
        HashSet<string> current = new HashSet<string>();
        foreach (object item in rows)
        {
            Dictionary<string, object> row = item as Dictionary<string, object>;
            if (row == null || !row.ContainsKey("id")) continue;
            string id = Convert.ToString(row["id"]);
            if (string.IsNullOrEmpty(id)) continue;
            string name = row.ContainsKey("name") ? Convert.ToString(row["name"]) : "";
            if (string.IsNullOrEmpty(name)) name = "A device";
            current.Add(id);
            lock (names) { names[id] = name; }
            bool isNew;
            lock (shown) { isNew = shown.Add(id); }
            if (isNew) ShowToast(RequestToastXml(id, name), Tag(id));
        }
        List<string> gone = new List<string>();
        lock (shown)
        {
            foreach (string id in shown) if (!current.Contains(id)) gone.Add(id);
            foreach (string id in gone) shown.Remove(id);
        }
        foreach (string id in gone) HideToast(id);
    }

    static string Http(string method, string url, string body)
    {
        try
        {
            HttpWebRequest request = (HttpWebRequest)WebRequest.Create(url);
            request.Method = method;
            request.Timeout = 4000;
            request.ReadWriteTimeout = 4000;
            request.Proxy = null;
            if (body != null)
            {
                byte[] bytes = Encoding.UTF8.GetBytes(body);
                request.ContentType = "application/json; charset=utf-8";
                request.ContentLength = bytes.Length;
                using (Stream s = request.GetRequestStream()) s.Write(bytes, 0, bytes.Length);
            }
            using (HttpWebResponse response = (HttpWebResponse)request.GetResponse())
            using (StreamReader reader = new StreamReader(response.GetResponseStream(), Encoding.UTF8))
            {
                return reader.ReadToEnd();
            }
        }
        catch (WebException ex)
        {
            HttpWebResponse response = ex.Response as HttpWebResponse;
            if (response != null) response.Close();
            return null;
        }
        catch
        {
            return null;
        }
    }

    static string Xml(string text)
    {
        return (text ?? "").Replace("&", "&amp;").Replace("<", "&lt;").Replace(">", "&gt;").Replace("\"", "&quot;").Replace("'", "&apos;");
    }

    static string Tag(string id)
    {
        string clean = Regex.Replace(id ?? "", "[^A-Za-z0-9]", "");
        return clean.Length > 16 ? clean.Substring(0, 16) : clean;
    }

    public static string RequestToastXml(string id, string name)
    {
        string safeId = Uri.EscapeDataString(id ?? "");
        return "<toast launch=\"" + Protocol + ":review\" activationType=\"protocol\">" +
            "<visual><binding template=\"ToastGeneric\">" +
            "<text>Drivebay join request</text>" +
            "<text>" + Xml((string.IsNullOrEmpty(name) ? "A device" : name) + " is trying to join your network.") + "</text>" +
            "</binding></visual>" +
            "<actions>" +
            "<action content=\"Deny\" activationType=\"protocol\" arguments=\"" + Protocol + ":deny/" + safeId + "\"/>" +
            "<action content=\"Approve\" activationType=\"protocol\" arguments=\"" + Protocol + ":approve/" + safeId + "\"/>" +
            "<action content=\"Review\" activationType=\"protocol\" arguments=\"" + Protocol + ":review\"/>" +
            "</actions></toast>";
    }

    static void ShowResult(string id, string text)
    {
        string xml = "<toast><visual><binding template=\"ToastGeneric\">" +
            "<text>Drivebay join request</text><text>" + Xml(text) + "</text>" +
            "</binding></visual></toast>";
        ShowToast(xml, Tag(id));
    }

    static string PsQuote(string text)
    {
        return "'" + (text ?? "").Replace("'", "''") + "'";
    }

    static void ShowToast(string xml, string tag)
    {
        string script =
            "$ErrorActionPreference='Stop';" +
            "[Windows.UI.Notifications.ToastNotificationManager,Windows.UI.Notifications,ContentType=WindowsRuntime]|Out-Null;" +
            "[Windows.Data.Xml.Dom.XmlDocument,Windows.Data.Xml.Dom.XmlDocument,ContentType=WindowsRuntime]|Out-Null;" +
            "$d=New-Object Windows.Data.Xml.Dom.XmlDocument;$d.LoadXml(" + PsQuote(xml) + ");" +
            "$t=New-Object Windows.UI.Notifications.ToastNotification $d;$t.Tag=" + PsQuote(tag) + ";$t.Group='drivebay-join';" +
            "[Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier(" + PsQuote(AppId) + ").Show($t)";
        RunPowerShell(script, false);
    }

    static void HideToast(string id)
    {
        string script =
            "[Windows.UI.Notifications.ToastNotificationManager,Windows.UI.Notifications,ContentType=WindowsRuntime]|Out-Null;" +
            "[Windows.UI.Notifications.ToastNotificationManager]::History.Remove(" + PsQuote(Tag(id)) + ",'drivebay-join'," + PsQuote(AppId) + ")";
        RunPowerShell(script, false);
    }

    static void RunPowerShell(string script, bool wait)
    {
        try
        {
            string encoded = Convert.ToBase64String(Encoding.Unicode.GetBytes(script));
            System.Diagnostics.ProcessStartInfo info = new System.Diagnostics.ProcessStartInfo();
            info.FileName = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.System), "WindowsPowerShell\\v1.0\\powershell.exe");
            info.Arguments = "-NoProfile -NonInteractive -ExecutionPolicy Bypass -WindowStyle Hidden -EncodedCommand " + encoded;
            info.UseShellExecute = false;
            info.CreateNoWindow = true;
            System.Diagnostics.Process p = System.Diagnostics.Process.Start(info);
            if (p == null) return;
            if (wait) { p.WaitForExit(30000); p.Dispose(); }
            else ThreadPool.QueueUserWorkItem(delegate { try { p.WaitForExit(15000); p.Dispose(); } catch { } });
        }
        catch (Exception ex)
        {
            Log("toast failed: " + ex.Message);
        }
    }

    static string ExePath()
    {
        return System.Diagnostics.Process.GetCurrentProcess().MainModule.FileName;
    }

    /** Register drivebay-join: for this user, and a Start menu shortcut carrying the app id so toasts show as Drivebay. */
    static void RegisterProtocol()
    {
        try
        {
            using (RegistryKey key = Registry.CurrentUser.CreateSubKey("Software\\Classes\\" + Protocol))
            {
                key.SetValue("", "URL:Drivebay join request");
                key.SetValue("URL Protocol", "");
                using (RegistryKey command = key.CreateSubKey("shell\\open\\command"))
                {
                    command.SetValue("", "\"" + ExePath() + "\" \"%1\"");
                }
            }
        }
        catch (Exception ex)
        {
            Log("join protocol registration failed: " + ex.Message);
        }
        try
        {
            EnsureShortcut();
        }
        catch (Exception ex)
        {
            Log("join shortcut failed: " + ex.Message);
        }
    }

    static void EnsureShortcut()
    {
        string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "Microsoft\\Windows\\Start Menu\\Programs");
        string link = Path.Combine(dir, "Drivebay.lnk");
        string marker = Path.Combine(Home(), "tray-join-shortcut.txt");
        string exe = ExePath();
        try
        {
            if (File.Exists(marker) && File.Exists(link) && File.ReadAllText(marker).Trim() == exe) return;
        }
        catch { }
        string script =
            "$ErrorActionPreference='Stop';" +
            "$code=@'\n" + ShortcutCode + "\n'@;" +
            "Add-Type -TypeDefinition $code;" +
            "[DrivebayShortcut]::Make(" + PsQuote(link) + "," + PsQuote(exe) + "," + PsQuote(AppId) + ")";
        RunPowerShell(script, true);
        try
        {
            Directory.CreateDirectory(Home());
            File.WriteAllText(marker, exe);
        }
        catch { }
    }

    const string ShortcutCode = @"
using System;
using System.Runtime.InteropServices;
using System.Runtime.InteropServices.ComTypes;

public static class DrivebayShortcut
{
    [ComImport, Guid(""00021401-0000-0000-C000-000000000046"")]
    class CShellLink { }

    [ComImport, InterfaceType(ComInterfaceType.InterfaceIsIUnknown), Guid(""000214F9-0000-0000-C000-000000000046"")]
    interface IShellLinkW
    {
        void GetPath([Out, MarshalAs(UnmanagedType.LPWStr)] System.Text.StringBuilder pszFile, int cch, IntPtr pfd, uint fFlags);
        void GetIDList(out IntPtr ppidl);
        void SetIDList(IntPtr pidl);
        void GetDescription([Out, MarshalAs(UnmanagedType.LPWStr)] System.Text.StringBuilder pszName, int cch);
        void SetDescription([MarshalAs(UnmanagedType.LPWStr)] string pszName);
        void GetWorkingDirectory([Out, MarshalAs(UnmanagedType.LPWStr)] System.Text.StringBuilder pszDir, int cch);
        void SetWorkingDirectory([MarshalAs(UnmanagedType.LPWStr)] string pszDir);
        void GetArguments([Out, MarshalAs(UnmanagedType.LPWStr)] System.Text.StringBuilder pszArgs, int cch);
        void SetArguments([MarshalAs(UnmanagedType.LPWStr)] string pszArgs);
        void GetHotkey(out short pwHotkey);
        void SetHotkey(short wHotkey);
        void GetShowCmd(out int piShowCmd);
        void SetShowCmd(int iShowCmd);
        void GetIconLocation([Out, MarshalAs(UnmanagedType.LPWStr)] System.Text.StringBuilder pszIconPath, int cch, out int piIcon);
        void SetIconLocation([MarshalAs(UnmanagedType.LPWStr)] string pszIconPath, int iIcon);
        void SetRelativePath([MarshalAs(UnmanagedType.LPWStr)] string pszPathRel, uint dwReserved);
        void Resolve(IntPtr hwnd, uint fFlags);
        void SetPath([MarshalAs(UnmanagedType.LPWStr)] string pszFile);
    }

    [ComImport, InterfaceType(ComInterfaceType.InterfaceIsIUnknown), Guid(""886D8EEB-8CF2-4446-8D02-CDBA1DBDCF99"")]
    interface IPropertyStore
    {
        void GetCount(out uint cProps);
        void GetAt(uint iProp, out PropertyKey pkey);
        void GetValue(ref PropertyKey key, out PropVariant pv);
        void SetValue(ref PropertyKey key, ref PropVariant pv);
        void Commit();
    }

    [StructLayout(LayoutKind.Sequential, Pack = 4)]
    struct PropertyKey
    {
        public Guid fmtid;
        public uint pid;
    }

    [StructLayout(LayoutKind.Explicit)]
    struct PropVariant
    {
        [FieldOffset(0)] public ushort vt;
        [FieldOffset(8)] public IntPtr p;
    }

    public static void Make(string linkPath, string exe, string appId)
    {
        IShellLinkW link = (IShellLinkW)new CShellLink();
        bool existed = System.IO.File.Exists(linkPath);
        if (existed) ((IPersistFile)link).Load(linkPath, 0);
        else
        {
            link.SetPath(exe);
            link.SetDescription(""Drivebay"");
        }
        IPropertyStore store = (IPropertyStore)link;
        PropertyKey key = new PropertyKey { fmtid = new Guid(""9F4C2855-9F79-4B39-A8D0-E1D42DE1D5F3""), pid = 5 };
        PropVariant value = new PropVariant { vt = 31, p = Marshal.StringToCoTaskMemUni(appId) };
        store.SetValue(ref key, ref value);
        store.Commit();
        ((IPersistFile)link).Save(linkPath, true);
        Marshal.FreeCoTaskMem(value.p);
    }
}
";
}
