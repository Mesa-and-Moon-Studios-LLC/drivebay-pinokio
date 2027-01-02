// Session helper for the optional remote desktop add-on.
// Runs inside the tray app, which is in the signed-in user's session.
// The Drivebay service may be LocalSystem in session 0, so it asks this
// helper over 127.0.0.1. Off unless a viewer is connected; the listener
// itself only answers requests that present the shared secret.
using System;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Windows.Forms;

internal static class RemoteDesktopHelper
{
    static TcpListener listener;
    static string token;
    static string infoPath;
    static int port;
    static readonly object gate = new object();

    [DllImport("user32.dll")]
    static extern bool SetCursorPos(int X, int Y);

    [DllImport("user32.dll")]
    static extern void mouse_event(int dwFlags, int dx, int dy, int dwData, int dwExtraInfo);

    [DllImport("kernel32.dll")]
    static extern uint WTSGetActiveConsoleSessionId();

    public static void Start()
    {
        lock (gate)
        {
            if (listener != null) return;
            try
            {
                token = NewToken();
                listener = new TcpListener(IPAddress.Loopback, 0);
                listener.Start();
                port = ((IPEndPoint)listener.LocalEndpoint).Port;
                infoPath = Path.Combine(Path.Combine(Home(), "data"), "remote-desktop-helper.json");
                WriteInfo();
                Thread thread = new Thread(AcceptLoop);
                thread.IsBackground = true;
                thread.Start();
            }
            catch
            {
                listener = null;
            }
        }
    }

    public static void Stop()
    {
        lock (gate)
        {
            try { if (listener != null) listener.Stop(); } catch { }
            listener = null;
            try { if (infoPath != null && File.Exists(infoPath)) File.Delete(infoPath); } catch { }
        }
    }

    static string Home()
    {
        return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Drivebay");
    }

    static string NewToken()
    {
        byte[] bytes = new byte[32];
        using (RandomNumberGenerator rng = RandomNumberGenerator.Create()) rng.GetBytes(bytes);
        StringBuilder sb = new StringBuilder(bytes.Length * 2);
        for (int i = 0; i < bytes.Length; i++) sb.Append(bytes[i].ToString("x2"));
        return sb.ToString();
    }

    static void WriteInfo()
    {
        string dir = Path.GetDirectoryName(infoPath);
        Directory.CreateDirectory(dir);
        int session = ProcessSession();
        string json = "{\n  \"port\": " + port + ",\n  \"token\": \"" + token + "\",\n  \"session\": " + session + ",\n  \"pid\": " + ProcessId() + "\n}\n";
        File.WriteAllText(infoPath, json, new UTF8Encoding(false));
    }

    static int ProcessId()
    {
        return System.Diagnostics.Process.GetCurrentProcess().Id;
    }

    static int ProcessSession()
    {
        try { return System.Diagnostics.Process.GetCurrentProcess().SessionId; }
        catch { return -1; }
    }

    static void AcceptLoop()
    {
        while (listener != null)
        {
            TcpClient client = null;
            try { client = listener.AcceptTcpClient(); }
            catch { break; }
            if (client == null) continue;
            Thread worker = new Thread(HandleClient);
            worker.IsBackground = true;
            worker.Start(client);
        }
    }

    static void HandleClient(object state)
    {
        TcpClient client = (TcpClient)state;
        try
        {
            client.NoDelay = true;
            NetworkStream stream = client.GetStream();
            stream.ReadTimeout = 15000;
            stream.WriteTimeout = 15000;
            byte[] header = ReadExact(stream, 4);
            int length = BitConverter.ToInt32(header, 0);
            if (length < 2 || length > 65536) return;
            string json = Encoding.UTF8.GetString(ReadExact(stream, length));
            string given = JsonString(json, "token");
            if (!FixedEquals(given, token))
            {
                WriteJson(stream, "{\"ok\":false,\"error\":\"unauthorized\"}", null);
                return;
            }
            string op = JsonString(json, "op");
            if (op == "capture") Capture(stream);
            else if (op == "pointer")
            {
                Pointer(JsonInt(json, "x"), JsonInt(json, "y"), JsonInt(json, "buttons"), JsonInt(json, "last"));
                WriteJson(stream, "{\"ok\":true,\"session\":" + ProcessSession() + "}", null);
            }
            else if (op == "key")
            {
                Key(JsonInt(json, "keysym"), JsonInt(json, "down") != 0);
                WriteJson(stream, "{\"ok\":true,\"session\":" + ProcessSession() + "}", null);
            }
            else if (op == "ping")
            {
                WriteJson(stream, "{\"ok\":true,\"session\":" + ProcessSession() + ",\"console\":" + WTSGetActiveConsoleSessionId() + "}", null);
            }
            else WriteJson(stream, "{\"ok\":false,\"error\":\"unknown\"}", null);
        }
        catch
        {
        }
        finally
        {
            try { client.Close(); } catch { }
        }
    }

    static void Capture(NetworkStream stream)
    {
        Rectangle bounds = Screen.PrimaryScreen.Bounds;
        using (Bitmap bmp = new Bitmap(bounds.Width, bounds.Height, PixelFormat.Format32bppArgb))
        {
            using (Graphics g = Graphics.FromImage(bmp))
            {
                g.CopyFromScreen(bounds.Location, Point.Empty, bounds.Size);
            }
            BitmapData data = bmp.LockBits(new Rectangle(0, 0, bmp.Width, bmp.Height), ImageLockMode.ReadOnly, PixelFormat.Format32bppArgb);
            int stride = data.Stride;
            byte[] raw = new byte[stride * bmp.Height];
            Marshal.Copy(data.Scan0, raw, 0, raw.Length);
            bmp.UnlockBits(data);
            byte[] pixels;
            if (stride == bmp.Width * 4) pixels = raw;
            else
            {
                pixels = new byte[bmp.Width * bmp.Height * 4];
                for (int y = 0; y < bmp.Height; y++)
                    Buffer.BlockCopy(raw, y * stride, pixels, y * bmp.Width * 4, bmp.Width * 4);
            }
            string json = "{\"ok\":true,\"width\":" + bmp.Width + ",\"height\":" + bmp.Height + ",\"session\":" + ProcessSession() + ",\"bytes\":" + pixels.Length + "}";
            WriteJson(stream, json, pixels);
        }
    }

    static int lastButtons = 0;

    static void Pointer(int x, int y, int buttons, int last)
    {
        if (x < 0) x = 0;
        if (y < 0) y = 0;
        SetCursorPos(x, y);
        int previous = last;
        int changed = previous ^ buttons;
        if ((changed & 1) != 0) mouse_event((buttons & 1) != 0 ? 0x0002 : 0x0004, 0, 0, 0, 0);
        if ((changed & 2) != 0) mouse_event((buttons & 2) != 0 ? 0x0020 : 0x0040, 0, 0, 0, 0);
        if ((changed & 4) != 0) mouse_event((buttons & 4) != 0 ? 0x0008 : 0x0010, 0, 0, 0, 0);
        if ((buttons & 8) != 0) mouse_event(0x0800, 0, 0, 120, 0);
        if ((buttons & 16) != 0) mouse_event(0x0800, 0, 0, -120, 0);
        lastButtons = buttons & 7;
    }

    static void Key(int keysym, bool down)
    {
        string name = KeyName(keysym);
        if (name == null) return;
        if (name.Length == 1)
        {
            if (!down) return;
            string escaped = name;
            if ("+^%~(){}".IndexOf(escaped) >= 0) escaped = "{" + escaped + "}";
            SendKeys.SendWait(escaped);
            return;
        }
        // SendKeys has no key-up. Send the key on press only.
        if (!down) return;
        SendKeys.SendWait("{" + name + "}");
    }

    static string KeyName(int keysym)
    {
        switch (keysym)
        {
            case 0xff08: return "BACKSPACE";
            case 0xff09: return "TAB";
            case 0xff0d: return "ENTER";
            case 0xff1b: return "ESC";
            case 0xff50: return "HOME";
            case 0xff51: return "LEFT";
            case 0xff52: return "UP";
            case 0xff53: return "RIGHT";
            case 0xff54: return "DOWN";
            case 0xff55: return "PGUP";
            case 0xff56: return "PGDN";
            case 0xff57: return "END";
            case 0xff63: return "INSERT";
            case 0xffff: return "DELETE";
            case 0xffbe: return "F1";
            case 0xffbf: return "F2";
            case 0xffc0: return "F3";
            case 0xffc1: return "F4";
            case 0xffc2: return "F5";
            case 0xffc3: return "F6";
            case 0xffc4: return "F7";
            case 0xffc5: return "F8";
            case 0xffc6: return "F9";
            case 0xffc7: return "F10";
            case 0xffc8: return "F11";
            case 0xffc9: return "F12";
        }
        if (keysym >= 0x20 && keysym <= 0x7e) return ((char)keysym).ToString();
        return null;
    }

    static byte[] ReadExact(NetworkStream stream, int count)
    {
        byte[] buf = new byte[count];
        int off = 0;
        while (off < count)
        {
            int n = stream.Read(buf, off, count - off);
            if (n <= 0) throw new EndOfStreamException();
            off += n;
        }
        return buf;
    }

    static void WriteJson(NetworkStream stream, string json, byte[] payload)
    {
        byte[] body = Encoding.UTF8.GetBytes(json);
        byte[] len = BitConverter.GetBytes(body.Length);
        stream.Write(len, 0, 4);
        stream.Write(body, 0, body.Length);
        if (payload != null && payload.Length > 0) stream.Write(payload, 0, payload.Length);
        stream.Flush();
    }

    static bool FixedEquals(string a, string b)
    {
        if (a == null || b == null || a.Length != b.Length) return false;
        int diff = 0;
        for (int i = 0; i < a.Length; i++) diff |= a[i] ^ b[i];
        return diff == 0;
    }

    static string JsonString(string json, string key)
    {
        string needle = "\"" + key + "\"";
        int at = json.IndexOf(needle);
        if (at < 0) return null;
        int colon = json.IndexOf(':', at + needle.Length);
        if (colon < 0) return null;
        int q1 = json.IndexOf('"', colon + 1);
        if (q1 < 0) return null;
        int q2 = json.IndexOf('"', q1 + 1);
        if (q2 < 0) return null;
        return json.Substring(q1 + 1, q2 - q1 - 1);
    }

    static int JsonInt(string json, string key)
    {
        string needle = "\"" + key + "\"";
        int at = json.IndexOf(needle);
        if (at < 0) return 0;
        int colon = json.IndexOf(':', at + needle.Length);
        if (colon < 0) return 0;
        int i = colon + 1;
        while (i < json.Length && (json[i] == ' ' || json[i] == '\t')) i++;
        int start = i;
        if (i < json.Length && json[i] == '-') i++;
        while (i < json.Length && json[i] >= '0' && json[i] <= '9') i++;
        int value;
        if (int.TryParse(json.Substring(start, i - start), out value)) return value;
        return 0;
    }
}
