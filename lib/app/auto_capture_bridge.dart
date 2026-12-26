import 'dart:async';

import 'package:flutter/foundation.dart' hide Category;
import 'package:flutter/services.dart';

import 'ai/ai_entry_parser.dart';
import 'build_config.dart';
import 'category_suggest.dart';
import 'models.dart';
import 'veri_fin_controller.dart';

/// 自动识账配置（与原生 [CapturePrefs] 对齐）。
class AutoCaptureConfig {
  const AutoCaptureConfig({
    this.enabled = false,
    this.wechatEnabled = true,
    this.alipayEnabled = true,
    this.islandDurationSec = 15,
  });

  final bool enabled;
  final bool wechatEnabled;
  final bool alipayEnabled;
  final int islandDurationSec;

  AutoCaptureConfig copyWith({
    bool? enabled,
    bool? wechatEnabled,
    bool? alipayEnabled,
    int? islandDurationSec,
  }) {
    return AutoCaptureConfig(
      enabled: enabled ?? this.enabled,
      wechatEnabled: wechatEnabled ?? this.wechatEnabled,
      alipayEnabled: alipayEnabled ?? this.alipayEnabled,
      islandDurationSec: islandDurationSec ?? this.islandDurationSec,
    );
  }

  factory AutoCaptureConfig.fromMap(Map<Object?, Object?> map) {
    return AutoCaptureConfig(
      enabled: map['enabled'] == true,
      wechatEnabled: map['wechatEnabled'] != false,
      alipayEnabled: map['alipayEnabled'] != false,
      islandDurationSec: (map['islandDurationSec'] as num?)?.toInt() ?? 15,
    );
  }

  Map<String, Object?> toMap() => <String, Object?>{
    'enabled': enabled,
    'wechatEnabled': wechatEnabled,
    'alipayEnabled': alipayEnabled,
    'islandDurationSec': islandDurationSec,
  };
}

/// 4 项系统权限与服务实时存活状态。
class AutoCapturePermissionStatus {
  const AutoCapturePermissionStatus({
    this.supported = false,
    this.accessibilityEnabled = false,
    this.accessibilityRunning = false,
    this.notificationListenerEnabled = false,
    this.notificationListenerConnected = false,
    this.overlayGranted = false,
    this.batteryOptimizationIgnored = false,
  });

  final bool supported;
  final bool accessibilityEnabled;
  final bool accessibilityRunning;
  final bool notificationListenerEnabled;
  final bool notificationListenerConnected;
  final bool overlayGranted;
  final bool batteryOptimizationIgnored;

  factory AutoCapturePermissionStatus.fromMap(Map<Object?, Object?> map) {
    return AutoCapturePermissionStatus(
      supported: map['supported'] == true,
      accessibilityEnabled: map['accessibilityEnabled'] == true,
      accessibilityRunning: map['accessibilityRunning'] == true,
      notificationListenerEnabled: map['notificationListenerEnabled'] == true,
      notificationListenerConnected:
          map['notificationListenerConnected'] == true,
      overlayGranted: map['overlayGranted'] == true,
      batteryOptimizationIgnored: map['batteryOptimizationIgnored'] == true,
    );
  }
}

/// 原生端环形记录的单条抓包诊断日志。
class AutoCaptureDiagnostic {
  const AutoCaptureDiagnostic({
    required this.timestampMs,
    required this.sourceApp,
    required this.channel,
    required this.status,
    required this.reason,
    required this.rawSummary,
    this.amount,
    this.merchant,
    this.type,
    this.payChannel,
  });

  final int timestampMs;
  final String sourceApp;
  final String channel;
  final String status;
  final String reason;
  final String rawSummary;
  final double? amount;
  final String? merchant;
  final String? type;
  final String? payChannel;

  DateTime get timestamp => DateTime.fromMillisecondsSinceEpoch(timestampMs);

  factory AutoCaptureDiagnostic.fromMap(Map<Object?, Object?> map) {
    return AutoCaptureDiagnostic(
      timestampMs: (map['timestampMs'] as num?)?.toInt() ?? 0,
      sourceApp: map['sourceApp']?.toString() ?? '',
      channel: map['channel']?.toString() ?? '',
      status: map['status']?.toString() ?? '',
      reason: map['reason']?.toString() ?? '',
      rawSummary: map['rawSummary']?.toString() ?? '',
      amount: (map['amount'] as num?)?.toDouble(),
      merchant: map['merchant']?.toString(),
      type: map['type']?.toString(),
      payChannel: map['payChannel']?.toString(),
    );
  }
}

/// 从灵动岛确认或点击「详情编辑」传回 Flutter 的账单载荷。
class CapturedBillPayload {
  const CapturedBillPayload({
    required this.amount,
    required this.type,
    required this.merchant,
    required this.payChannel,
    required this.sourceApp,
    required this.sourceLabel,
    required this.channel,
    required this.categoryId,
    required this.accountId,
    required this.occurredAt,
  });

  final double amount;
  final EntryType type;
  final String merchant;
  final String payChannel;
  final String sourceApp;
  final String sourceLabel;
  final String channel;
  final String categoryId;
  final String accountId;
  final DateTime occurredAt;

  factory CapturedBillPayload.fromMap(Map<Object?, Object?> map) {
    final amount = (map['amount'] as num?)?.toDouble() ?? 0.0;
    final rawType = map['type']?.toString() ?? 'expense';
    final type = rawType == 'income' ? EntryType.income : EntryType.expense;
    final ts = (map['occurredAtMs'] as num?)?.toInt();
    return CapturedBillPayload(
      amount: amount,
      type: type,
      merchant: map['merchant']?.toString().trim() ?? '',
      payChannel: map['payChannel']?.toString().trim() ?? '',
      sourceApp: map['sourceApp']?.toString() ?? '',
      sourceLabel: map['sourceLabel']?.toString() ?? '',
      channel: map['channel']?.toString() ?? '',
      categoryId: map['categoryId']?.toString() ?? '',
      accountId: map['accountId']?.toString() ?? '',
      occurredAt: ts != null && ts > 0
          ? DateTime.fromMillisecondsSinceEpoch(ts)
          : DateTime.now(),
    );
  }
}

/// `verifin/auto_capture` MethodChannel 封装（仅 GitHub 自分发 Android 版启用）。
class AutoCaptureBridge {
  AutoCaptureBridge._();

  static const MethodChannel channel = MethodChannel('verifin/auto_capture');

  /// 编译期 + 平台门控：Google Play 版（SELF_UPDATE=false）隐藏并禁用自动识账。
  static bool get supported =>
      kSelfUpdateEnabled &&
      !kIsWeb &&
      defaultTargetPlatform == TargetPlatform.android;

  static Future<bool> isNativeSupported() async {
    if (!supported) return false;
    try {
      return await channel.invokeMethod<bool>('isSupported') ?? false;
    } on MissingPluginException {
      // Widget 测试或非 Android 宿主无原生实现。
      return false;
    }
  }

  static Future<AutoCaptureConfig> getConfig() async {
    if (!supported) return const AutoCaptureConfig();
    try {
      final raw = await channel.invokeMethod<Map<Object?, Object?>>(
        'getConfig',
      );
      if (raw == null) return const AutoCaptureConfig();
      return AutoCaptureConfig.fromMap(raw);
    } on MissingPluginException {
      return const AutoCaptureConfig();
    }
  }

  static Future<void> updateConfig(AutoCaptureConfig config) async {
    if (!supported) return;
    await channel.invokeMethod<bool>('updateConfig', config.toMap());
  }

  static Future<AutoCapturePermissionStatus> getPermissionStatus() async {
    if (!supported) return const AutoCapturePermissionStatus();
    try {
      final raw = await channel.invokeMethod<Map<Object?, Object?>>(
        'getPermissionStatus',
      );
      if (raw == null) return const AutoCapturePermissionStatus();
      return AutoCapturePermissionStatus.fromMap(raw);
    } on MissingPluginException {
      return const AutoCapturePermissionStatus();
    }
  }

  static Future<void> openAccessibilitySettings() async {
    if (!supported) return;
    await channel.invokeMethod<void>('openAccessibilitySettings');
  }

  static Future<void> openNotificationListenerSettings() async {
    if (!supported) return;
    await channel.invokeMethod<void>('openNotificationListenerSettings');
  }

  static Future<void> openOverlaySettings() async {
    if (!supported) return;
    await channel.invokeMethod<void>('openOverlaySettings');
  }

  static Future<void> openBatteryOptimizationSettings() async {
    if (!supported) return;
    await channel.invokeMethod<void>('openBatteryOptimizationSettings');
  }

  static Future<void> openAppDetailsSettings() async {
    if (!supported) return;
    await channel.invokeMethod<void>('openAppDetailsSettings');
  }

  static Future<bool> rebindNotificationListener() async {
    if (!supported) return false;
    return await channel.invokeMethod<bool>('rebindNotificationListener') ??
        false;
  }

  static Future<List<AutoCaptureDiagnostic>> getDiagnostics() async {
    if (!supported) return const <AutoCaptureDiagnostic>[];
    try {
      final raw = await channel.invokeMethod<List<Object?>>('getDiagnostics');
      if (raw == null) return const <AutoCaptureDiagnostic>[];
      return raw
          .whereType<Map<Object?, Object?>>()
          .map(AutoCaptureDiagnostic.fromMap)
          .toList(growable: false);
    } on MissingPluginException {
      return const <AutoCaptureDiagnostic>[];
    }
  }

  static Future<void> clearDiagnostics() async {
    if (!supported) return;
    await channel.invokeMethod<void>('clearDiagnostics');
  }

  static Future<bool> triggerMockBill() async {
    if (!supported) return false;
    return await channel.invokeMethod<bool>('triggerMockBill') ?? false;
  }

  static Future<CapturedBillPayload?> consumePendingEditDraft() async {
    if (!supported) return null;
    try {
      final raw = await channel.invokeMethod<Map<Object?, Object?>>(
        'consumePendingEditDraft',
      );
      if (raw == null) return null;
      return CapturedBillPayload.fromMap(raw);
    } on MissingPluginException {
      return null;
    }
  }

  static Future<void> syncCatalog({
    required List<Category> categories,
    required List<Account> accounts,
    required String? defaultAccountId,
  }) async {
    if (!supported) return;
    try {
      await channel.invokeMethod<void>('syncCatalog', <String, Object?>{
        'categories': categories
            .where(
              (c) =>
                  c.type == EntryType.expense || c.type == EntryType.income,
            )
            .map(
              (c) => <String, Object?>{
                'id': c.id,
                'name': c.label,
                'type': c.type.storageValue,
              },
            )
            .toList(growable: false),
        'accounts': accounts
            .where((a) => !a.hidden)
            .map((a) => <String, Object?>{'id': a.id, 'name': a.name})
            .toList(growable: false),
        'defaultAccountId': defaultAccountId,
      });
    } on MissingPluginException {
      // Widget 测试宿主无原生通道。
    }
  }
}

typedef AutoCaptureEditDraftHandler =
    Future<void> Function(AiEntryDraft draft);

/// 自动识账协调器：挂接单例控制器与 `verifin/auto_capture` 通道。
///
/// 职责：
/// 1. 监听控制器变化并把分类/账户快照同步给原生灵动岛；
/// 2. 接收灵动岛「✓ 确认」回调，调用 [VeriFinController.addEntry] 正式入账；
/// 3. 接收灵动岛「详情编辑」回调，转为 [AiEntryDraft] 交给前台壳打开记账页。
class AutoCaptureCoordinator {
  AutoCaptureCoordinator(this.controller);

  final VeriFinController controller;

  static AutoCaptureEditDraftHandler? _editDraftHandler;
  static AiEntryDraft? _queuedDraft;

  int _lastCatalogHash = 0;

  static void setEditDraftHandler(AutoCaptureEditDraftHandler handler) {
    _editDraftHandler = handler;
    final pending = _queuedDraft;
    if (pending != null) {
      _queuedDraft = null;
      unawaited(handler(pending));
    }
  }

  static void clearEditDraftHandler() {
    _editDraftHandler = null;
  }

  Future<void> start() async {
    if (!AutoCaptureBridge.supported) return;
    controller.addListener(_onControllerChanged);
    AutoCaptureBridge.channel.setMethodCallHandler(_handleInboundCall);
    try {
      await _syncCatalogIfNeeded(force: true);
      await AutoCaptureBridge.channel.invokeMethod<bool>('ready');
    } on MissingPluginException {
      // 测试环境无 Android 原生侧。
    } catch (error) {
      controller.logger?.error(
        'Auto capture coordinator start failed',
        source: 'auto_capture',
        error: error,
      );
    }
  }

  Future<void> checkPendingEditDraft() async {
    if (!AutoCaptureBridge.supported) return;
    try {
      final payload = await AutoCaptureBridge.consumePendingEditDraft();
      if (payload != null) {
        await _dispatchEditDraft(payload);
      }
    } catch (error) {
      controller.logger?.error(
        'Consume pending auto capture edit draft failed',
        source: 'auto_capture',
        error: error,
      );
    }
  }

  Future<Object?> _handleInboundCall(MethodCall call) async {
    switch (call.method) {
      case 'commitCapturedBill':
        final raw = call.arguments as Map<Object?, Object?>?;
        if (raw == null) return false;
        final payload = CapturedBillPayload.fromMap(raw);
        return commitBill(payload);
      case 'openEditDraft':
        final raw = call.arguments as Map<Object?, Object?>?;
        if (raw == null) return false;
        final payload = CapturedBillPayload.fromMap(raw);
        await _dispatchEditDraft(payload);
        return true;
      default:
        throw MissingPluginException();
    }
  }

  /// 把用户在灵动岛点击「✓ 确认」的账单写入账本。
  bool commitBill(CapturedBillPayload payload) {
    if (payload.amount <= 0) return false;
    final resolved = resolveDraft(controller, payload);
    final entry = LedgerEntry(
      id: 'ac_${DateTime.now().microsecondsSinceEpoch}',
      bookId: controller.activeBook.id,
      type: resolved.type,
      amount: resolved.amount,
      categoryId: resolved.categoryId,
      accountId: resolved.accountId,
      note: resolved.note,
      occurredAt: resolved.occurredAt,
    );
    controller.addEntry(entry);
    controller.logger?.info(
      'Committed auto-captured bill: ${resolved.type.storageValue} '
      '${resolved.amount} (${resolved.note})',
      source: 'auto_capture',
    );
    return true;
  }

  Future<void> _dispatchEditDraft(CapturedBillPayload payload) async {
    final draft = resolveDraft(controller, payload);
    final handler = _editDraftHandler;
    if (handler != null) {
      await handler(draft);
    } else {
      _queuedDraft = draft;
    }
  }

  void _onControllerChanged() {
    unawaited(_syncCatalogIfNeeded());
  }

  Future<void> _syncCatalogIfNeeded({bool force = false}) async {
    final categories = controller.categories;
    final accounts = controller.accounts.where((a) => !a.hidden).toList();
    final defaultId = controller.defaultAccountId;
    final hash = Object.hash(
      defaultId,
      Object.hashAll(categories.map((c) => '${c.id}:${c.label}:${c.type}')),
      Object.hashAll(accounts.map((a) => '${a.id}:${a.name}')),
    );
    if (!force && hash == _lastCatalogHash) return;
    _lastCatalogHash = hash;
    try {
      await AutoCaptureBridge.syncCatalog(
        categories: categories,
        accounts: accounts,
        defaultAccountId: defaultId,
      );
    } catch (error) {
      controller.logger?.error(
        'Sync catalog to auto capture failed',
        source: 'auto_capture',
        error: error,
      );
    }
  }

  void dispose() {
    if (AutoCaptureBridge.supported) {
      controller.removeListener(_onControllerChanged);
      AutoCaptureBridge.channel.setMethodCallHandler(null);
    }
  }

  /// 将原生载荷解析为有效 [AiEntryDraft]（校验分类与账户，结合历史习惯做二次纠偏）。
  static AiEntryDraft resolveDraft(
    VeriFinController controller,
    CapturedBillPayload payload,
  ) {
    final visibleAccounts = controller.accounts
        .where((a) => !a.hidden)
        .toList(growable: false);
    final catsOfType = controller.categories
        .where((c) => c.type == payload.type)
        .toList(growable: false);

    // 1. 优先保留用户在灵动岛选中的有效分类；否则按历史记账习惯兜底。
    var categoryId = catsOfType.any((c) => c.id == payload.categoryId)
        ? payload.categoryId
        : '';
    if (categoryId.isEmpty && controller.autoSuggestEnabled) {
      final suggestion = suggestEntry(
        history: controller.entries,
        expenseCategoryIds: controller.categories
            .where((c) => c.type == EntryType.expense)
            .map((c) => c.id)
            .toSet(),
        incomeCategoryIds: controller.categories
            .where((c) => c.type == EntryType.income)
            .map((c) => c.id)
            .toSet(),
        note: payload.merchant,
        amount: payload.amount,
        hour: payload.occurredAt.hour,
        forcedType: payload.type,
      );
      if (suggestion.categoryId != null &&
          catsOfType.any((c) => c.id == suggestion.categoryId)) {
        categoryId = suggestion.categoryId!;
      }
    }
    if (categoryId.isEmpty && catsOfType.isNotEmpty) {
      categoryId = catsOfType.first.id;
    }

    // 2. 校验账户：优先灵动岛选中账户 -> 默认账户 -> 首个可见账户 -> 无账户。
    var accountId = visibleAccounts.any((a) => a.id == payload.accountId)
        ? payload.accountId
        : '';
    if (accountId.isEmpty &&
        controller.defaultAccountId != null &&
        visibleAccounts.any((a) => a.id == controller.defaultAccountId)) {
      accountId = controller.defaultAccountId!;
    }
    if (accountId.isEmpty && visibleAccounts.isNotEmpty) {
      accountId = visibleAccounts.first.id;
    }

    // 3. 拼装简洁备注：商户名（若支付渠道非默认/有辨识度且未包含在商户里则附后）。
    final merchant = payload.merchant;
    final channel = payload.payChannel;
    final note = merchant.isEmpty
        ? (channel.isEmpty ? payload.sourceLabel : channel)
        : (channel.isNotEmpty && !merchant.contains(channel)
              ? '$merchant · $channel'
              : merchant);

    return AiEntryDraft(
      type: payload.type,
      amount: payload.amount,
      categoryId: categoryId,
      accountId: accountId,
      toAccountId: null,
      note: note,
      occurredAt: payload.occurredAt,
    );
  }
}
