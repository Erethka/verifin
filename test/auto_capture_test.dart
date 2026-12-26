import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:verifin/app/auto_capture_bridge.dart';
import 'package:verifin/app/ledger_math.dart';
import 'package:verifin/app/models.dart';
import 'package:verifin/app/veri_fin_scope.dart';
import 'package:verifin/l10n/app_localizations.dart';
import 'package:verifin/pages/auto_capture_settings_page.dart';

import 'support/test_harness.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  useTestDatabases();

  tearDown(() {
    debugDefaultTargetPlatformOverride = null;
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(AutoCaptureBridge.channel, null);
  });

  test('AutoCaptureCoordinator commits confirmed bill into active ledger', () async {
    final controller = await makeController();
    final testAccount = Account(
      id: 'acc_wechat',
      bookId: controller.activeBook.id,
      name: '微信零钱',
      type: AccountType.cash,
      groupId: null,
      initialBalance: 0,
      iconCode: 'cash',
      note: '',
      includeInAssets: true,
      hidden: false,
    );
    controller.addAccount(testAccount);
    final coordinator = AutoCaptureCoordinator(controller);
    final beforeCount = controller.entries.length;
    final firstExpenseCat = controller.categories.firstWhere(
      (c) => c.type == EntryType.expense,
    );

    final ok = coordinator.commitBill(
      CapturedBillPayload.fromMap(<Object?, Object?>{
        'amount': 28.5,
        'type': 'expense',
        'merchant': '瑞幸咖啡',
        'payChannel': '微信零钱',
        'sourceApp': 'wechat',
        'sourceLabel': '微信',
        'channel': 'accessibility',
        'categoryId': firstExpenseCat.id,
        'accountId': testAccount.id,
        'occurredAtMs': DateTime(2026, 12, 26, 10, 30).millisecondsSinceEpoch,
      }),
    );

    expect(ok, isTrue);
    expect(controller.entries.length, beforeCount + 1);
    final latest = controller.entries.first;
    expect(latest.type, EntryType.expense);
    expect(latest.amount, 28.5);
    expect(latest.categoryId, firstExpenseCat.id);
    expect(latest.accountId, testAccount.id);
    expect(latest.note, '瑞幸咖啡 · 微信零钱');
  });

  test(
    'AutoCaptureCoordinator rejects non-positive amount and falls back to valid account/category',
    () async {
      final controller = await makeController();
      controller.addAccount(
        Account(
          id: 'acc_alipay',
          bookId: controller.activeBook.id,
          name: '支付宝',
          type: AccountType.cash,
          groupId: null,
          initialBalance: 0,
          iconCode: 'cash',
          note: '',
          includeInAssets: true,
          hidden: false,
        ),
      );
      final coordinator = AutoCaptureCoordinator(controller);

      expect(
        coordinator.commitBill(
          CapturedBillPayload.fromMap(<Object?, Object?>{
            'amount': 0,
            'type': 'expense',
            'merchant': '无效账单',
          }),
        ),
        isFalse,
      );

      final draft = AutoCaptureCoordinator.resolveDraft(
        controller,
        CapturedBillPayload.fromMap(<Object?, Object?>{
          'amount': 99.0,
          'type': 'income',
          'merchant': '发薪',
          'payChannel': '',
          'sourceApp': 'alipay',
          'sourceLabel': '支付宝',
          'channel': 'notification',
          'categoryId': 'non_existent_cat',
          'accountId': 'non_existent_acc',
        }),
      );
      expect(draft.type, EntryType.income);
      expect(
        controller.categories.any((c) => c.id == draft.categoryId),
        isTrue,
      );
      expect(controller.accounts.any((a) => a.id == draft.accountId), isTrue);
      expect(draft.note, '发薪');
    },
  );

  testWidgets(
    'AutoCaptureSettingsPage renders permissions, switches, OriginOS guide, and diagnostics',
    (tester) async {
      debugDefaultTargetPlatformOverride = TargetPlatform.android;
      final controller = await makeController();

      var config = <String, Object?>{
        'enabled': false,
        'wechatEnabled': true,
        'alipayEnabled': true,
        'islandDurationSec': 15,
      };
      var mockTriggered = false;
      var diagnostics = <Map<String, Object?>>[
        <String, Object?>{
          'timestampMs': DateTime(2026, 12, 26, 14, 10).millisecondsSinceEpoch,
          'sourceApp': 'wechat',
          'channel': 'accessibility',
          'status': 'confirmed',
          'reason': 'user_confirmed',
          'rawSummary': '支付成功 | 瑞幸咖啡 | ¥18.50',
          'amount': 18.5,
          'merchant': '瑞幸咖啡',
          'type': 'expense',
          'payChannel': '微信零钱',
        },
      ];

      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(AutoCaptureBridge.channel, (call) async {
            switch (call.method) {
              case 'getConfig':
                return config;
              case 'updateConfig':
                config = Map<String, Object?>.from(
                  call.arguments as Map<Object?, Object?>,
                );
                return true;
              case 'getPermissionStatus':
                return <String, Object?>{
                  'supported': true,
                  'accessibilityEnabled': true,
                  'accessibilityRunning': true,
                  'notificationListenerEnabled': true,
                  'notificationListenerConnected': false,
                  'overlayGranted': true,
                  'batteryOptimizationIgnored': false,
                };
              case 'getDiagnostics':
                return diagnostics;
              case 'triggerMockBill':
                mockTriggered = true;
                return true;
              case 'clearDiagnostics':
                diagnostics = <Map<String, Object?>>[];
                return true;
              default:
                return true;
            }
          });

      await tester.pumpWidget(
        VeriFinScope(
          controller: controller,
          child: const MaterialApp(
            locale: Locale('zh'),
            supportedLocales: AppLocalizations.supportedLocales,
            localizationsDelegates: AppLocalizations.localizationsDelegates,
            home: AutoCaptureSettingsPage(),
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.text('自动识账（灵动岛）'), findsOneWidget);
      expect(find.text('发送模拟支付弹窗'), findsOneWidget);
      expect(find.text('运行中'), findsOneWidget);
      expect(find.text('已授权·休眠中'), findsOneWidget);
      expect(find.text('重新连接通知服务'), findsOneWidget);

      await tester.tap(find.text('发送模拟支付弹窗'));
      await tester.pumpAndSettle();
      expect(mockTriggered, isTrue);

      final guideToggle = find.text('查看 4 步设置，避免系统杀后台或识别不到');
      await tester.scrollUntilVisible(guideToggle, 120);
      await tester.ensureVisible(guideToggle);
      await tester.pumpAndSettle();
      await tester.tap(guideToggle);
      await tester.pumpAndSettle();
      final openAppInfo = find.text('打开 VeriFin 应用信息');
      await tester.scrollUntilVisible(openAppInfo, 120);
      expect(openAppInfo, findsOneWidget);

      final expectedHeadline = '瑞幸咖啡 · ${formatExpenseAmount(18.5)}';
      await tester.scrollUntilVisible(find.text(expectedHeadline), 120);
      expect(find.text(expectedHeadline), findsOneWidget);
      expect(find.text('已记账'), findsOneWidget);
    },
  );
}
