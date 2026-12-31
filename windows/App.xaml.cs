using System.Windows;
using Forms = System.Windows.Forms;

namespace Xfer;

public partial class App : Application
{
    private Mutex? instance;
    private EventWaitHandle? show;
    private Sender? sender;
    private Forms.NotifyIcon? tray;
    private MainWindow? window;

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);
        // Two copies would share one identity and compete for the same phones.
        show = new EventWaitHandle(false, EventResetMode.AutoReset, @"Local\Xfer.Show");
        instance = new Mutex(true, @"Local\Xfer.Instance", out var first);
        if (!first)
        {
            show.Set();
            Shutdown();
            return;
        }
        ThreadPool.RegisterWaitForSingleObject(show, (_, _) => Dispatcher.BeginInvoke(Open), null, Timeout.Infinite, false);

        try { sender = new Sender(Settings.Load(Settings.DefaultDirectory)); }
        catch (Exception error)
        {
            MessageBox.Show($"Couldn’t read Xfer’s settings. {error.Message}", "Xfer", MessageBoxButton.OK, MessageBoxImage.Error);
            Shutdown(1);
            return;
        }
        window = new MainWindow(sender);
        MainWindow = window;
        window.HiddenToTray += Hint;

        var menu = new Forms.ContextMenuStrip();
        menu.Items.Add("Open Xfer", null, (_, _) => Open());
        menu.Items.Add("Quit Xfer", null, (_, _) => Quit());
        using var stream = GetResourceStream(new Uri("Assets/Xfer.ico", UriKind.Relative)).Stream;
        tray = new Forms.NotifyIcon
        {
            Icon = new System.Drawing.Icon(stream, Forms.SystemInformation.SmallIconSize),
            Text = "Xfer", ContextMenuStrip = menu, Visible = true,
        };
        tray.MouseClick += (_, click) => { if (click.Button == Forms.MouseButtons.Left) Open(); };
        Open();
    }

    private void Open()
    {
        if (window == null) return;
        window.Show();
        if (window.WindowState == WindowState.Minimized) window.WindowState = WindowState.Normal;
        window.Activate();
    }

    private void Hint()
    {
        if (sender == null || sender.Settings.TrayHintShown) return;
        sender.Settings.TrayHintShown = true;
        sender.Settings.Save();
        tray?.ShowBalloonTip(5000, "Xfer is still running",
            "Phones can keep sending files. Quit from the tray icon’s menu.", Forms.ToolTipIcon.Info);
    }

    private void Quit()
    {
        if (window is { Busy: true } && MessageBox.Show("A transfer is still running. Quit anyway?", "Xfer",
                MessageBoxButton.YesNo, MessageBoxImage.Warning) != MessageBoxResult.Yes) return;
        Shutdown();
    }

    protected override void OnExit(ExitEventArgs e)
    {
        tray?.Dispose();
        sender?.Dispose();
        instance?.Dispose();
        base.OnExit(e);
    }
}
