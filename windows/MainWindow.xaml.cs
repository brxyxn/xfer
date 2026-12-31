using System.ComponentModel;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using Microsoft.Win32;
using QRCoder;

namespace Xfer;

public partial class MainWindow : Window
{
    private readonly Sender sender;
    public event Action? HiddenToTray;
    public bool Busy => sender.Devices.Any(d => d.Receiving
        || d.Transfers.Any(t => t.State is TransferState.Sending or TransferState.Verifying or TransferState.Cancelling));

    public MainWindow(Sender sender)
    {
        this.sender = sender;
        DataContext = sender;
        InitializeComponent();
        sender.PropertyChanged += (_, _) => Render();
        sender.Devices.CollectionChanged += (_, _) => Render();
        Render();
    }

    private static Visibility If(bool shown) => shown ? Visibility.Visible : Visibility.Collapsed;

    private void Render()
    {
        var pairing = sender.Code != null && sender.Note == "";
        Heading.Text = pairing ? "Pair a device" : "Send files";
        PairView.Visibility = If(pairing);
        SendView.Visibility = If(!pairing && sender.Selected != null);
        NoteView.Visibility = If(sender.Note != "");
        CloseCode.Visibility = If(pairing && sender.Devices.Count > 0);
        OpenSettings.Visibility = If(CloseCode.Visibility != Visibility.Visible);
        Qr.Source = pairing ? QrImage(sender.Code!) : null;
    }

    private static BitmapImage QrImage(string code)
    {
        using var data = QRCodeGenerator.GenerateQrCode(code, QRCodeGenerator.ECCLevel.M);
        var image = new BitmapImage();
        image.BeginInit();
        image.CacheOption = BitmapCacheOption.OnLoad;
        image.StreamSource = new MemoryStream(new PngByteQRCode(data).GetGraphic(8, false));
        image.EndInit();
        image.Freeze();
        return image;
    }

    // Phones can send at any time, so closing the window keeps the listener running in the tray.
    protected override void OnClosing(CancelEventArgs e)
    {
        base.OnClosing(e);
        if (Application.Current.Dispatcher.HasShutdownStarted) return;
        e.Cancel = true;
        Hide();
        HiddenToTray?.Invoke();
    }

    private void OnCloseCode(object s, RoutedEventArgs e) => sender.HideCode();
    private void OnRegenerate(object s, RoutedEventArgs e) => sender.ShowCode();
    private void OnRetryConnection(object s, RoutedEventArgs e) => sender.Reset();
    private void OnSettings(object s, RoutedEventArgs e) => new SettingsWindow(sender) { Owner = this }.ShowDialog();

    private void OnCopy(object s, RoutedEventArgs e)
    {
        try { Clipboard.SetDataObject(sender.Diagnostics.Report, true); }
        catch (System.Runtime.InteropServices.COMException) { } // Another app holds the clipboard.
    }

    private void OnManage(object s, RoutedEventArgs e)
    {
        if (sender.Selected is not { } device) return;
        var menu = new ContextMenu { PlacementTarget = (Button)s, Placement = System.Windows.Controls.Primitives.PlacementMode.Bottom };
        void Add(string header, Action action)
        {
            var item = new MenuItem { Header = header };
            item.Click += (_, _) => action();
            menu.Items.Add(item);
        }
        Add("Rename…", () =>
        {
            var dialog = new RenameWindow(device.Peer) { Owner = this };
            if (dialog.ShowDialog() == true) sender.Rename(device, dialog.Value);
        });
        if (device.Online || device.Receiving) Add("Disconnect", () => sender.Pause(device));
        menu.Items.Add(new Separator());
        Add("Forget device", () =>
        {
            if (MessageBox.Show(this, $"Forget {device.Peer}? You’ll need to scan a new code to connect it again.", "Xfer",
                    MessageBoxButton.OKCancel, MessageBoxImage.Warning) == MessageBoxResult.OK) sender.Forget(device);
        });
        menu.IsOpen = true;
    }

    private void OnSelect(object s, RoutedEventArgs e)
    {
        var device = sender.Selected;
        var dialog = new OpenFileDialog { Multiselect = true, Title = "Select files to send" };
        if (dialog.ShowDialog(this) == true) device?.Enqueue(dialog.FileNames);
    }

    private void OnDrag(object s, DragEventArgs e)
    {
        var accepted = sender.Selected?.Online == true && e.Data.GetDataPresent(DataFormats.FileDrop);
        e.Effects = accepted ? DragDropEffects.Copy : DragDropEffects.None;
        e.Handled = true;
        Target(accepted);
    }

    private void OnDragLeave(object s, DragEventArgs e) => Target(false);

    private void OnDrop(object s, DragEventArgs e)
    {
        Target(false);
        if (e.Data.GetData(DataFormats.FileDrop) is string[] files) sender.Selected?.Enqueue(files);
    }

    private void Target(bool active)
    {
        DropTitle.Text = active ? "Release to send" : "Drag and drop files to send";
        DropEdge.Stroke = new SolidColorBrush(Color.FromArgb((byte)(active ? 0xA6 : 0x2E), 255, 255, 255));
    }

    private static Transfer Item(object s) => (Transfer)((FrameworkElement)s).DataContext;
    private Device DeviceOf(object s) => sender.Devices.First(d => d.Transfers.Contains(Item(s)));
    private void OnCancel(object s, RoutedEventArgs e) => DeviceOf(s).Cancel(Item(s));
    private void OnRetry(object s, RoutedEventArgs e) => DeviceOf(s).Retry(Item(s));
    private void OnDismiss(object s, RoutedEventArgs e) => DeviceOf(s).Dismiss(Item(s));
}
