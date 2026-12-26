import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../app/app_theme.dart';
import '../app/auto_capture_bridge.dart';
import '../app/common_widgets.dart';
import '../app/ledger_math.dart';
import '../app/veri_fin_scope.dart';
import '../l10n/app_localizations.dart';

/// 微信 / 支付宝自动识账 + 灵动岛悬浮确认设置与实时诊断页（仅 github flavor 显示）。
class AutoCaptureSettingsPage extends StatefulWidget {
  const AutoCaptureSettingsPage({super.key});

  @override
  State<AutoCaptureSettingsPage> createState() =>
      _AutoCaptureSettingsPageState();
}

class _AutoCaptureSettingsPageState extends State<AutoCaptureSettingsPage>
    with WidgetsBindingObserver {
  AutoCaptureConfig _config = const AutoCaptureConfig();
  AutoCapturePermissionStatus _permissions =
      const AutoCapturePermissionStatus();
  List<AutoCaptureDiagnostic> _diagnostics = const <AutoCaptureDiagnostic>[];
  bool _loading = true;
  bool _originOsExpanded = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _refreshAll();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      _refreshAll();
    }
  }

  Future<void> _refreshAll() async {
    try {
      final results = await Future.wait<Object>(<Future<Object>>[
        AutoCaptureBridge.getConfig(),
        AutoCaptureBridge.getPermissionStatus(),
        AutoCaptureBridge.getDiagnostics(),
      ]);
      if (!mounted) return;
      setState(() {
        _config = results[0] as AutoCaptureConfig;
        _permissions = results[1] as AutoCapturePermissionStatus;
        _diagnostics = results[2] as List<AutoCaptureDiagnostic>;
        _loading = false;
      });
    } catch (error) {
      if (!mounted) return;
      VeriFinScope.of(context).logger?.error(
        'Failed to load auto capture state',
        source: 'auto_capture',
        error: error,
      );
      setState(() => _loading = false);
    }
  }

  Future<void> _updateConfig(AutoCaptureConfig next) async {
    final prev = _config;
    setState(() => _config = next);
    try {
      await AutoCaptureBridge.updateConfig(next);
    } catch (error) {
      if (!mounted) return;
      VeriFinScope.of(context).logger?.error(
        'Failed to update auto capture config',
        source: 'auto_capture',
        error: error,
      );
      setState(() => _config = prev);
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text(AppLocalizations.of(context).saveFailed)),
      );
    }
  }

  Future<void> _sendMockPopup() async {
    final l10n = AppLocalizations.of(context);
    try {
      final ok = await AutoCaptureBridge.triggerMockBill();
      if (!mounted) return;
      if (ok) {
        ScaffoldMessenger.of(context)
          ..clearSnackBars()
          ..showSnackBar(SnackBar(content: Text(l10n.autoCaptureTestSent)));
      } else {
        ScaffoldMessenger.of(context)
          ..clearSnackBars()
          ..showSnackBar(
            SnackBar(content: Text(l10n.autoCaptureTestNeedOverlay)),
          );
        await AutoCaptureBridge.openOverlaySettings();
      }
      await _refreshAll();
    } catch (error) {
      if (!mounted) return;
      VeriFinScope.of(context).logger?.error(
        'Failed to trigger mock bill popup',
        source: 'auto_capture',
        error: error,
      );
    }
  }

  Future<void> _rebindNls() async {
    final l10n = AppLocalizations.of(context);
    try {
      await AutoCaptureBridge.rebindNotificationListener();
      if (!mounted) return;
      ScaffoldMessenger.of(context)
        ..clearSnackBars()
        ..showSnackBar(SnackBar(content: Text(l10n.autoCaptureRebindNlsDone)));
      await Future<void>.delayed(const Duration(milliseconds: 500));
      if (!mounted) return;
      await _refreshAll();
    } catch (error) {
      if (!mounted) return;
      VeriFinScope.of(context).logger?.error(
        'Failed to rebind notification listener',
        source: 'auto_capture',
        error: error,
      );
    }
  }

  Future<void> _copyDiagnostics() async {
    final l10n = AppLocalizations.of(context);
    final buffer = StringBuffer();
    buffer.writeln(
      'VeriFin AutoCapture Diagnostics (${_diagnostics.length} items)',
    );
    buffer.writeln(
      'Permissions: a11y=${_permissions.accessibilityEnabled}/${_permissions.accessibilityRunning}, '
      'nls=${_permissions.notificationListenerEnabled}/${_permissions.notificationListenerConnected}, '
      'overlay=${_permissions.overlayGranted}, '
      'batteryIgnored=${_permissions.batteryOptimizationIgnored}',
    );
    for (final d in _diagnostics) {
      final t = d.timestamp.toIso8601String();
      buffer.writeln(
        '[$t] ${d.sourceApp}/${d.channel} status=${d.status} reason=${d.reason} '
        'merchant=${d.merchant ?? "-"} amount=${d.amount ?? "-"} raw=${d.rawSummary}',
      );
    }
    await Clipboard.setData(ClipboardData(text: buffer.toString()));
    if (!mounted) return;
    ScaffoldMessenger.of(context)
      ..clearSnackBars()
      ..showSnackBar(SnackBar(content: Text(l10n.autoCaptureDiagCopied)));
  }

  Future<void> _clearDiagnostics() async {
    final l10n = AppLocalizations.of(context);
    final confirmed = await showConfirmDialog(
      context,
      title: l10n.autoCaptureDiagClear,
      message: l10n.autoCaptureDiagClearConfirm,
      confirmLabel: l10n.autoCaptureDiagClear,
      destructive: true,
    );
    if (!mounted || !confirmed) return;
    try {
      await AutoCaptureBridge.clearDiagnostics();
      if (!mounted) return;
      await _refreshAll();
      if (!mounted) return;
      ScaffoldMessenger.of(context)
        ..clearSnackBars()
        ..showSnackBar(SnackBar(content: Text(l10n.autoCaptureDiagCleared)));
    } catch (error) {
      if (!mounted) return;
      VeriFinScope.of(context).logger?.error(
        'Failed to clear auto capture diagnostics',
        source: 'auto_capture',
        error: error,
      );
    }
  }

  Future<void> _openSystemPage(Future<void> Function() action) async {
    try {
      await action();
    } catch (error) {
      if (!mounted) return;
      VeriFinScope.of(context).logger?.error(
        'Failed to open system settings',
        source: 'auto_capture',
        error: error,
      );
    }
  }

  @override
  Widget build(BuildContext context) {
    final l10n = AppLocalizations.of(context);
    final scheme = Theme.of(context).colorScheme;

    return Scaffold(
      body: SafeArea(
        child: VeriPage(
          child: ListView(
            padding: const EdgeInsets.fromLTRB(14, 8, 14, 28),
            children: <Widget>[
              VeriHeader(
                title: l10n.autoCaptureTitle,
                subtitle: l10n.autoCaptureSubtitle,
                showBack: true,
                actions: <Widget>[
                  HeaderAction(
                    icon: Icons.refresh_rounded,
                    tooltip: l10n.autoCaptureDiagRefresh,
                    onPressed: _refreshAll,
                  ),
                ],
              ),
              const SizedBox(height: 10),
              VeriCard(
                child: Row(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: <Widget>[
                    const VeriIconBox(
                      icon: Icons.bolt_rounded,
                      color: veriRoyal,
                      size: 38,
                    ),
                    const SizedBox(width: 12),
                    Expanded(
                      child: Text(
                        l10n.autoCaptureIntro,
                        style: Theme.of(context).textTheme.bodySmall?.copyWith(
                          color: scheme.onSurface.withValues(alpha: 0.78),
                          height: 1.45,
                        ),
                      ),
                    ),
                  ],
                ),
              ),
              const SizedBox(height: 12),
              SectionLabel(l10n.autoCaptureSectionSwitch),
              VeriCard(
                child: Column(
                  children: <Widget>[
                    CompactSwitchRow(
                      icon: Icons.power_settings_new_rounded,
                      title: Text(l10n.autoCaptureMasterLabel),
                      subtitle: Text(l10n.autoCaptureMasterDesc),
                      value: _config.enabled,
                      onChanged: (value) =>
                          _updateConfig(_config.copyWith(enabled: value)),
                    ),
                    const Divider(height: 1),
                    CompactSwitchRow(
                      icon: Icons.chat_bubble_outline_rounded,
                      title: Text(l10n.autoCaptureWechatLabel),
                      subtitle: Text(l10n.autoCaptureWechatDesc),
                      value: _config.wechatEnabled,
                      onChanged: (value) =>
                          _updateConfig(_config.copyWith(wechatEnabled: value)),
                    ),
                    const Divider(height: 1),
                    CompactSwitchRow(
                      icon: Icons.account_balance_wallet_outlined,
                      title: Text(l10n.autoCaptureAlipayLabel),
                      subtitle: Text(l10n.autoCaptureAlipayDesc),
                      value: _config.alipayEnabled,
                      onChanged: (value) =>
                          _updateConfig(_config.copyWith(alipayEnabled: value)),
                    ),
                    const Divider(height: 1),
                    Padding(
                      padding: const EdgeInsets.only(top: 10, bottom: 2),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: <Widget>[
                          FilledButton.icon(
                            onPressed: _loading ? null : _sendMockPopup,
                            icon: const Icon(
                              Icons.notifications_active_outlined,
                              size: 18,
                            ),
                            label: Text(l10n.autoCaptureTestButton),
                          ),
                          const SizedBox(height: 6),
                          Text(
                            l10n.autoCaptureTestHint,
                            textAlign: TextAlign.center,
                            style: Theme.of(context).textTheme.labelSmall
                                ?.copyWith(
                                  color: scheme.onSurface.withValues(
                                    alpha: 0.56,
                                  ),
                                ),
                          ),
                        ],
                      ),
                    ),
                  ],
                ),
              ),
              const SizedBox(height: 12),
              SectionLabel(l10n.autoCaptureSectionPermissions),
              VeriCard(
                child: Column(
                  children: <Widget>[
                    _PermissionStatusRow(
                      icon: Icons.accessibility_new_rounded,
                      title: l10n.autoCapturePermAccessibility,
                      subtitle: l10n.autoCapturePermAccessibilityDesc,
                      state: _permissions.accessibilityRunning
                          ? _LightState.good
                          : (_permissions.accessibilityEnabled
                                ? _LightState.warn
                                : _LightState.off),
                      statusText: _permissions.accessibilityRunning
                          ? l10n.autoCaptureStatusActive
                          : (_permissions.accessibilityEnabled
                                ? l10n.autoCaptureStatusDormant
                                : l10n.autoCaptureStatusMissing),
                      onTap: () => _openSystemPage(
                        AutoCaptureBridge.openAccessibilitySettings,
                      ),
                    ),
                    const Divider(height: 1),
                    _PermissionStatusRow(
                      icon: Icons.notifications_outlined,
                      title: l10n.autoCapturePermNls,
                      subtitle: l10n.autoCapturePermNlsDesc,
                      state: _permissions.notificationListenerConnected
                          ? _LightState.good
                          : (_permissions.notificationListenerEnabled
                                ? _LightState.warn
                                : _LightState.off),
                      statusText: _permissions.notificationListenerConnected
                          ? l10n.autoCaptureStatusActive
                          : (_permissions.notificationListenerEnabled
                                ? l10n.autoCaptureStatusDormant
                                : l10n.autoCaptureStatusMissing),
                      onTap: () => _openSystemPage(
                        AutoCaptureBridge.openNotificationListenerSettings,
                      ),
                    ),
                    if (_permissions.notificationListenerEnabled &&
                        !_permissions.notificationListenerConnected) ...<Widget>[
                      Align(
                        alignment: Alignment.centerRight,
                        child: TextButton.icon(
                          onPressed: _rebindNls,
                          icon: const Icon(Icons.sync_rounded, size: 16),
                          label: Text(l10n.autoCaptureRebindNls),
                        ),
                      ),
                    ],
                    const Divider(height: 1),
                    _PermissionStatusRow(
                      icon: Icons.layers_outlined,
                      title: l10n.autoCapturePermOverlay,
                      subtitle: l10n.autoCapturePermOverlayDesc,
                      state: _permissions.overlayGranted
                          ? _LightState.good
                          : _LightState.off,
                      statusText: _permissions.overlayGranted
                          ? l10n.autoCaptureStatusGranted
                          : l10n.autoCaptureStatusMissing,
                      onTap: () =>
                          _openSystemPage(AutoCaptureBridge.openOverlaySettings),
                    ),
                    const Divider(height: 1),
                    _PermissionStatusRow(
                      icon: Icons.battery_charging_full_rounded,
                      title: l10n.autoCapturePermBattery,
                      subtitle: l10n.autoCapturePermBatteryDesc,
                      state: _permissions.batteryOptimizationIgnored
                          ? _LightState.good
                          : _LightState.warn,
                      statusText: _permissions.batteryOptimizationIgnored
                          ? l10n.autoCaptureStatusGranted
                          : l10n.autoCaptureStatusMissing,
                      onTap: () => _openSystemPage(
                        AutoCaptureBridge.openBatteryOptimizationSettings,
                      ),
                    ),
                  ],
                ),
              ),
              const SizedBox(height: 12),
              SectionLabel(l10n.autoCaptureSectionOriginOs),
              VeriCard(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: <Widget>[
                    InkWell(
                      borderRadius: BorderRadius.circular(veriRadiusSm),
                      onTap: () => setState(
                        () => _originOsExpanded = !_originOsExpanded,
                      ),
                      child: Padding(
                        padding: const EdgeInsets.symmetric(vertical: 4),
                        child: Row(
                          children: <Widget>[
                            const VeriIconBox(
                              icon: Icons.smartphone_rounded,
                              color: veriWarning,
                              size: 34,
                            ),
                            const SizedBox(width: 10),
                            Expanded(
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.start,
                                children: <Widget>[
                                  Text(
                                    l10n.autoCaptureSectionOriginOs,
                                    style: Theme.of(context)
                                        .textTheme
                                        .titleSmall
                                        ?.copyWith(fontWeight: FontWeight.w700),
                                  ),
                                  const SizedBox(height: 2),
                                  Text(
                                    l10n.autoCaptureOriginOsExpand,
                                    style: Theme.of(context).textTheme.bodySmall
                                        ?.copyWith(
                                          color: scheme.onSurface.withValues(
                                            alpha: 0.6,
                                          ),
                                        ),
                                  ),
                                ],
                              ),
                            ),
                            Icon(
                              _originOsExpanded
                                  ? Icons.expand_less_rounded
                                  : Icons.expand_more_rounded,
                            ),
                          ],
                        ),
                      ),
                    ),
                    if (_originOsExpanded) ...<Widget>[
                      const Divider(height: 18),
                      _GuideStep(
                        title: l10n.autoCaptureOriginOsStep1Title,
                        body: l10n.autoCaptureOriginOsStep1Body,
                      ),
                      const SizedBox(height: 10),
                      _GuideStep(
                        title: l10n.autoCaptureOriginOsStep2Title,
                        body: l10n.autoCaptureOriginOsStep2Body,
                      ),
                      const SizedBox(height: 10),
                      _GuideStep(
                        title: l10n.autoCaptureOriginOsStep3Title,
                        body: l10n.autoCaptureOriginOsStep3Body,
                      ),
                      const SizedBox(height: 10),
                      _GuideStep(
                        title: l10n.autoCaptureOriginOsStep4Title,
                        body: l10n.autoCaptureOriginOsStep4Body,
                      ),
                      const SizedBox(height: 12),
                      OutlinedButton.icon(
                        onPressed: () => _openSystemPage(
                          AutoCaptureBridge.openAppDetailsSettings,
                        ),
                        icon: const Icon(Icons.app_settings_alt_outlined),
                        label: Text(l10n.autoCaptureOpenAppInfo),
                      ),
                    ],
                  ],
                ),
              ),
              const SizedBox(height: 12),
              Row(
                children: <Widget>[
                  Expanded(
                    child: SectionLabel(l10n.autoCaptureSectionDiagnostics),
                  ),
                  TextButton(
                    onPressed: _diagnostics.isEmpty ? null : _copyDiagnostics,
                    child: Text(l10n.autoCaptureDiagCopy),
                  ),
                  TextButton(
                    onPressed: _diagnostics.isEmpty ? null : _clearDiagnostics,
                    child: Text(l10n.autoCaptureDiagClear),
                  ),
                ],
              ),
              VeriCard(
                child: _diagnostics.isEmpty
                    ? Padding(
                        padding: const EdgeInsets.symmetric(vertical: 12),
                        child: Text(
                          l10n.autoCaptureDiagEmpty,
                          style: Theme.of(context).textTheme.bodySmall
                              ?.copyWith(
                                color: scheme.onSurface.withValues(alpha: 0.6),
                                height: 1.45,
                              ),
                        ),
                      )
                    : Column(
                        children: <Widget>[
                          for (final item in _diagnostics.indexed) ...<Widget>[
                            if (item.$1 > 0) const Divider(height: 14),
                            _DiagnosticTile(record: item.$2),
                          ],
                        ],
                      ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

enum _LightState { good, warn, off }

class _PermissionStatusRow extends StatelessWidget {
  const _PermissionStatusRow({
    required this.icon,
    required this.title,
    required this.subtitle,
    required this.state,
    required this.statusText,
    required this.onTap,
  });

  final IconData icon;
  final String title;
  final String subtitle;
  final _LightState state;
  final String statusText;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final dotColor = switch (state) {
      _LightState.good => veriIncome,
      _LightState.warn => veriWarning,
      _LightState.off => veriExpense,
    };
    return InkWell(
      borderRadius: BorderRadius.circular(veriRadiusSm),
      onTap: onTap,
      child: Padding(
        padding: const EdgeInsets.symmetric(vertical: 10),
        child: Row(
          children: <Widget>[
            Icon(icon, size: 20, color: scheme.onSurface.withValues(alpha: 0.72)),
            const SizedBox(width: 12),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: <Widget>[
                  Text(
                    title,
                    style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                      fontWeight: FontWeight.w700,
                    ),
                  ),
                  const SizedBox(height: 2),
                  Text(
                    subtitle,
                    style: Theme.of(context).textTheme.bodySmall?.copyWith(
                      color: scheme.onSurface.withValues(alpha: 0.56),
                    ),
                  ),
                ],
              ),
            ),
            const SizedBox(width: 8),
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
              decoration: BoxDecoration(
                color: dotColor.withValues(alpha: 0.14),
                borderRadius: BorderRadius.circular(veriRadiusSm),
              ),
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: <Widget>[
                  Container(
                    width: 7,
                    height: 7,
                    decoration: BoxDecoration(
                      color: dotColor,
                      shape: BoxShape.circle,
                    ),
                  ),
                  const SizedBox(width: 5),
                  Text(
                    statusText,
                    style: Theme.of(context).textTheme.labelSmall?.copyWith(
                      color: dotColor,
                      fontWeight: FontWeight.w700,
                    ),
                  ),
                ],
              ),
            ),
            const SizedBox(width: 4),
            Icon(
              Icons.chevron_right,
              size: 18,
              color: scheme.onSurface.withValues(alpha: 0.4),
            ),
          ],
        ),
      ),
    );
  }
}

class _GuideStep extends StatelessWidget {
  const _GuideStep({required this.title, required this.body});

  final String title;
  final String body;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: <Widget>[
        Text(
          title,
          style: Theme.of(
            context,
          ).textTheme.bodyMedium?.copyWith(fontWeight: FontWeight.w700),
        ),
        const SizedBox(height: 3),
        Text(
          body,
          style: Theme.of(context).textTheme.bodySmall?.copyWith(
            color: scheme.onSurface.withValues(alpha: 0.68),
            height: 1.4,
          ),
        ),
      ],
    );
  }
}

class _DiagnosticTile extends StatelessWidget {
  const _DiagnosticTile({required this.record});

  final AutoCaptureDiagnostic record;

  @override
  Widget build(BuildContext context) {
    final l10n = AppLocalizations.of(context);
    final scheme = Theme.of(context).colorScheme;
    final (badgeLabel, badgeColor) = switch (record.status) {
      'confirmed' => (l10n.autoCaptureStatusConfirmed, veriIncome),
      'matched' => (l10n.autoCaptureStatusMatched, veriRoyal),
      'dismissed' => (l10n.autoCaptureStatusDismissed, veriWarning),
      'deduped' => (l10n.autoCaptureStatusDeduped, veriBlue),
      'error' => (l10n.autoCaptureStatusError, veriExpense),
      _ => (l10n.autoCaptureStatusIgnored, scheme.onSurfaceVariant),
    };
    final sourceLabel = switch (record.sourceApp) {
      'wechat' => l10n.autoCaptureSourceWechat,
      'alipay' => l10n.autoCaptureSourceAlipay,
      _ => record.sourceApp,
    };
    final channelLabel = switch (record.channel) {
      'accessibility' => l10n.autoCaptureChannelAccessibility,
      'notification' => l10n.autoCaptureChannelNotification,
      'mock' => l10n.autoCaptureChannelMock,
      _ => record.channel,
    };
    final timeStr = formatTime(record.timestamp);
    final formattedAmount = record.amount == null
        ? null
        : (record.type == 'income'
              ? formatIncomeAmount(record.amount!)
              : formatExpenseAmount(record.amount!));
    final headline = record.merchant != null && formattedAmount != null
        ? '${record.merchant} · $formattedAmount'
        : record.reason;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: <Widget>[
        Row(
          children: <Widget>[
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
              decoration: BoxDecoration(
                color: badgeColor.withValues(alpha: 0.14),
                borderRadius: BorderRadius.circular(veriRadiusSm),
              ),
              child: Text(
                badgeLabel,
                style: Theme.of(context).textTheme.labelSmall?.copyWith(
                  color: badgeColor,
                  fontWeight: FontWeight.w700,
                ),
              ),
            ),
            const SizedBox(width: 6),
            Text(
              '$sourceLabel · $channelLabel',
              style: Theme.of(context).textTheme.labelSmall?.copyWith(
                fontWeight: FontWeight.w700,
                color: scheme.onSurface.withValues(alpha: 0.72),
              ),
            ),
            const Spacer(),
            Text(
              timeStr,
              style: Theme.of(context).textTheme.labelSmall?.copyWith(
                color: scheme.onSurface.withValues(alpha: 0.46),
              ),
            ),
          ],
        ),
        const SizedBox(height: 4),
        Text(
          headline,
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
          style: Theme.of(
            context,
          ).textTheme.bodySmall?.copyWith(fontWeight: FontWeight.w700),
        ),
        if (record.rawSummary.isNotEmpty) ...<Widget>[
          const SizedBox(height: 2),
          Text(
            '${record.reason} | ${record.rawSummary}',
            maxLines: 2,
            overflow: TextOverflow.ellipsis,
            style: Theme.of(context).textTheme.labelSmall?.copyWith(
              color: scheme.onSurface.withValues(alpha: 0.56),
            ),
          ),
        ],
      ],
    );
  }
}
