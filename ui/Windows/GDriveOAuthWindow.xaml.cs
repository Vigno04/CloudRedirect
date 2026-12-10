using System;
using System.Diagnostics;
using System.Threading;
using System.Windows;
using System.Windows.Media;
using CloudRedirect.Services;
using Wpf.Ui.Controls;

namespace CloudRedirect.Windows;

public partial class GDriveOAuthWindow : FluentWindow
{
    private readonly string _initialClientId;
    private readonly string _initialClientSecret;
    private CancellationTokenSource? _verifyCts;

    public bool Saved { get; private set; }
    public bool CredentialsChanged { get; private set; }
    public bool SignInRequested { get; private set; }
    public string ClientId { get; private set; }
    public string ClientSecret { get; private set; }

    public GDriveOAuthWindow(string? currentClientId, string? currentClientSecret)
    {
        InitializeComponent();
        MaxHeight = SystemParameters.WorkArea.Height - 48;

        _initialClientId = currentClientId?.Trim() ?? "";
        _initialClientSecret = currentClientSecret?.Trim() ?? "";
        ClientId = _initialClientId;
        ClientSecret = _initialClientSecret;

        ClientIdBox.Text = _initialClientId;
        ClientSecretBox.Password = _initialClientSecret;

        bool hasExisting = !string.IsNullOrEmpty(_initialClientId);
        // Collapse the 5-step guide when user already configured a personal key
        TutorialExpander.IsExpanded = !hasExisting;
        ResetDefaultButton.Visibility = hasExisting ? Visibility.Visible : Visibility.Collapsed;

        Closed += (_, _) =>
        {
            _verifyCts?.Cancel();
            _verifyCts?.Dispose();
        };
    }

    private void Input_Changed(object sender, System.Windows.Controls.TextChangedEventArgs e)
    {
        HideStatus();
    }

    private void SecretInput_Changed(object sender, RoutedEventArgs e)
    {
        HideStatus();
    }

    private void HideStatus()
    {
        StatusBanner.Visibility = Visibility.Collapsed;
    }

    private void ShowStatus(string message, bool isLoading, bool? isSuccess = null)
    {
        StatusBanner.Visibility = Visibility.Visible;
        StatusText.Text = message;

        if (isLoading)
        {
            VerifySpinner.Visibility = Visibility.Visible;
            StatusIcon.Visibility = Visibility.Collapsed;
            StatusBanner.Background = new SolidColorBrush(Color.FromArgb(0x22, 0x38, 0x98, 0xFF));
            StatusBanner.BorderBrush = new SolidColorBrush(Color.FromArgb(0x66, 0x4C, 0xC2, 0xFF));
        }
        else if (isSuccess == true)
        {
            VerifySpinner.Visibility = Visibility.Collapsed;
            StatusIcon.Visibility = Visibility.Visible;
            StatusIcon.Symbol = SymbolRegular.CheckmarkCircle20;
            StatusIcon.Foreground = new SolidColorBrush(Color.FromRgb(0x6A, 0xCC, 0x5B));
            StatusBanner.Background = new SolidColorBrush(Color.FromArgb(0x26, 0x2F, 0x7A, 0x2F));
            StatusBanner.BorderBrush = new SolidColorBrush(Color.FromArgb(0x88, 0x6A, 0x9F, 0x42));
        }
        else
        {
            VerifySpinner.Visibility = Visibility.Collapsed;
            StatusIcon.Visibility = Visibility.Visible;
            StatusIcon.Symbol = SymbolRegular.ErrorCircle20;
            StatusIcon.Foreground = new SolidColorBrush(Color.FromRgb(0xFF, 0x6B, 0x6B));
            StatusBanner.Background = new SolidColorBrush(Color.FromArgb(0x28, 0xC4, 0x2B, 0x1C));
            StatusBanner.BorderBrush = new SolidColorBrush(Color.FromArgb(0x99, 0xC4, 0x2B, 0x1C));
        }
    }

    private void SetBusy(bool busy)
    {
        ClientIdBox.IsEnabled = !busy;
        ClientSecretBox.IsEnabled = !busy;
        VerifyAndSaveButton.IsEnabled = !busy;
        ResetDefaultButton.IsEnabled = !busy;
    }

    private async void VerifyAndSave_Click(object sender, RoutedEventArgs e)
    {
        var cid = ClientIdBox.Text?.Trim() ?? "";
        var csec = ClientSecretBox.Password?.Trim() ?? "";

        var formatCheck = GDriveOAuthValidator.ValidateFormat(cid, csec);
        if (!formatCheck.IsOk)
        {
            ShowStatus(formatCheck.Message, isLoading: false, isSuccess: false);
            return;
        }

        if (formatCheck.IsDefaultReset)
        {
            CommitAndClose("", "");
            return;
        }

        _verifyCts?.Cancel();
        _verifyCts?.Dispose();
        _verifyCts = new CancellationTokenSource();

        SetBusy(true);
        ShowStatus("Verifying credentials with Google\u2026", isLoading: true);

        try
        {
            var result = await GDriveOAuthValidator.VerifyAsync(cid, csec, _verifyCts.Token);
            if (result.IsOk)
            {
                ShowStatus(result.Message, isLoading: false, isSuccess: true);
                CommitAndClose(cid, csec);
                return;
            }

            if (result.Status == OAuthVerifyStatus.NetworkError)
            {
                ShowStatus(result.Message, isLoading: false, isSuccess: false);
                bool saveAnyway = await Dialog.ChoiceAsync(
                    "Could not verify with Google",
                    $"{result.Message}\n\nThe credential format looks valid. Do you want to save them anyway?",
                    "Save Anyway",
                    "Cancel");
                if (saveAnyway)
                    CommitAndClose(cid, csec);
                return;
            }

            ShowStatus(result.Message, isLoading: false, isSuccess: false);
        }
        catch (OperationCanceledException)
        {
            // Window closed during verification
        }
        finally
        {
            SetBusy(false);
        }
    }

    private void ResetDefault_Click(object sender, RoutedEventArgs e)
    {
        CommitAndClose("", "");
    }

    private void CommitAndClose(string cid, string csec)
    {
        ClientId = cid;
        ClientSecret = csec;
        CredentialsChanged =
            !string.Equals(cid, _initialClientId, StringComparison.Ordinal) ||
            !string.Equals(csec, _initialClientSecret, StringComparison.Ordinal);
        SignInRequested = true;
        Saved = true;
        DialogResult = true;
        Close();
    }

    private void OpenGoogleConsole_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            Process.Start(new ProcessStartInfo
            {
                FileName = "https://console.cloud.google.com/apis/credentials",
                UseShellExecute = true
            });
        }
        catch { }
    }

    private void Cancel_Click(object sender, RoutedEventArgs e)
    {
        Saved = false;
        DialogResult = false;
        Close();
    }
}
