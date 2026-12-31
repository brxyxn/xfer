using System.Diagnostics;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using Microsoft.Win32;

namespace Xfer;

public sealed class RenameWindow : Window
{
    private readonly TextBox input;
    public string Value => input.Text;

    public RenameWindow(string name)
    {
        Title = "Rename device";
        Width = 340;
        SizeToContent = SizeToContent.Height;
        ResizeMode = ResizeMode.NoResize;
        ShowInTaskbar = false;
        WindowStartupLocation = WindowStartupLocation.CenterOwner;
        Background = (Brush)Application.Current.Resources["Charcoal"];
        input = new TextBox { Text = name, MaxLength = 60 };
        System.Windows.Automation.AutomationProperties.SetName(input, "Device name");
        var save = new Button { Content = "Save", IsDefault = true, Margin = new(0, 0, 8, 0) };
        save.Click += (_, _) => DialogResult = true;
        var buttons = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right, Margin = new(0, 16, 0, 0) };
        buttons.Children.Add(save);
        buttons.Children.Add(new Button { Content = "Cancel", IsCancel = true });
        var panel = new StackPanel { Margin = new(20) };
        panel.Children.Add(input);
        panel.Children.Add(buttons);
        Content = panel;
        Loaded += (_, _) => { input.Focus(); input.SelectAll(); };
    }
}

public sealed class SettingsWindow : Window
{
    private readonly Settings settings;
    private readonly TextBlock folder = new() { TextTrimming = TextTrimming.CharacterEllipsis, Margin = new(0, 6, 0, 10) };
    private readonly TextBlock error = new() { TextWrapping = TextWrapping.Wrap, Margin = new(0, 8, 0, 0) };

    public SettingsWindow(Sender sender)
    {
        settings = sender.Settings;
        Title = "Settings";
        Width = 470;
        SizeToContent = SizeToContent.Height;
        ResizeMode = ResizeMode.NoResize;
        ShowInTaskbar = false;
        WindowStartupLocation = WindowStartupLocation.CenterOwner;
        Background = (Brush)Application.Current.Resources["Charcoal"];

        var name = new TextBox { Text = settings.DeviceName ?? "", MaxLength = 60 };
        System.Windows.Automation.AutomationProperties.SetName(name, "Device name");
        var rename = new Button { Content = "Save", IsDefault = true, IsEnabled = false, Margin = new(8, 0, 0, 0) };
        name.TextChanged += (_, _) => rename.IsEnabled = name.Text.Trim() != (settings.DeviceName ?? "");
        rename.Click += (_, _) =>
        {
            sender.SetDeviceName(name.Text);
            name.Text = settings.DeviceName ?? "";
            rename.IsEnabled = false;
        };
        var naming = new DockPanel { Margin = new(0, 6, 0, 6) };
        DockPanel.SetDock(rename, Dock.Right);
        naming.Children.Add(rename);
        naming.Children.Add(name);

        var buttons = new StackPanel { Orientation = Orientation.Horizontal };
        Add(buttons, "Choose folder…", Choose);
        Add(buttons, "Use default", () => Save(null));
        Add(buttons, "Open folder", Open);

        var diagnostics = new CheckBox
        {
            Content = "Connection diagnostics", IsChecked = sender.Diagnostics.Enabled, Margin = new(0, 24, 0, 6),
        };
        diagnostics.Click += (_, _) => sender.Diagnostics.SetEnabled(diagnostics.IsChecked == true);

        var panel = new StackPanel { Margin = new(20) };
        panel.Children.Add(new TextBlock { Text = "Device name (optional)", FontWeight = FontWeights.SemiBold });
        panel.Children.Add(naming);
        panel.Children.Add(new TextBlock
        {
            Text = $"Phones show this name for this PC. Leave it empty to use {Environment.MachineName}.",
            TextWrapping = TextWrapping.Wrap, Foreground = (Brush)Application.Current.Resources["Muted"], FontSize = 12,
        });
        panel.Children.Add(new TextBlock { Text = "Receive folder", FontWeight = FontWeights.SemiBold, Margin = new(0, 24, 0, 0) });
        panel.Children.Add(folder);
        panel.Children.Add(buttons);
        panel.Children.Add(error);
        panel.Children.Add(diagnostics);
        panel.Children.Add(new TextBlock
        {
            Text = "Show recent connection events in Xfer. Reports may include local IP addresses and ports. Turning this off clears the report on this PC.",
            TextWrapping = TextWrapping.Wrap, Foreground = (Brush)Application.Current.Resources["Muted"], FontSize = 12,
        });
        Content = panel;
        Show(null);
    }

    private static void Add(Panel panel, string text, Action action)
    {
        var button = new Button { Content = text, Margin = new(0, 0, 8, 0) };
        button.Click += (_, _) => action();
        panel.Children.Add(button);
    }

    private void Show(string? problem)
    {
        folder.Text = settings.ReceiveFolder ?? "Downloads\\Xfer";
        folder.ToolTip = folder.Text;
        error.Text = problem ?? "";
        error.Visibility = problem == null ? Visibility.Collapsed : Visibility.Visible;
    }

    private void Save(string? path)
    {
        settings.ReceiveFolder = path;
        settings.Save();
        Show(null);
    }

    private void Choose()
    {
        var dialog = new OpenFolderDialog { Title = "Choose where received files are saved" };
        if (dialog.ShowDialog(this) == true) Save(dialog.FolderName);
    }

    private void Open()
    {
        try
        {
            Process.Start(new ProcessStartInfo(settings.OpenReceiveFolder()) { UseShellExecute = true })?.Dispose();
            Show(null);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or System.ComponentModel.Win32Exception)
        {
            Show("Choose the receive folder again or use the default.");
        }
    }
}
