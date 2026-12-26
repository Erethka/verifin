# 记账数据接入

## 截图与分享

用户从相册选图，或将账单图片、文本分享给 Veri Fin。图片先由本机离线 OCR 提取文字，再由用户配置的 AI 服务解析成草稿，交给记账页面确认保存。

- OCR 位于 `lib/app/screenshot_recognizer_*.dart`。
- AI 草稿解析位于 `lib/app/ai/ai_entry_parser.dart`。
- 页面入口位于 `lib/pages/capture_entry.dart`。
- Android 分享入口为 `ShareReceiverActivity`，转发到 `MainActivity`。

## 外部意图接口

自动化工具可以将用户选定的账单文本通过显式 Intent 送入 Veri Fin。应用复用相同的草稿解析与确认流程。接口和示例见 [自动化接入](../automation.md)。

## Muse 账单同步

Muse 的专用对话整理逐笔账单，通过连接器提交到用户配置的 HTTPS 服务。Veri Fin 下载明细后按固定来源和编号保存或更新账单。部署与授权见 [Muse 账单同步](../muse-sync.md)。

Android 界面和后台同步任务通过 `LedgerRuntime` 共用 Flutter 引擎与控制器。设备上的废弃采集偏好和待处理文字在应用启动时清理。

## 微信 / 支付宝自动识账（灵动岛，仅 `github` flavor）

面向无 Root Android 设备（如 iQOO / OriginOS）提供「无障碍页面节点（主）+ 通知监听（辅）」双轨本地采集，纯本地规则解析，不依赖远程 AI；支付完成后在屏幕顶部弹出灵动岛悬浮胶囊，**仅点击「✓ 确认」才落账**，关闭/上滑/超时绝不静默入账。

- **渠道隔离**：敏感权限（`SYSTEM_ALERT_WINDOW`、`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`）与服务（`PaymentAccessibilityService`、`PaymentNotificationListenerService`）仅声明于 `android/app/src/github/AndroidManifest.xml`，`play` flavor 完全不包含相关声明并在 Dart 侧隐藏设置入口。
- **原生模块**：位于 `android/app/src/main/kotlin/top/talyra42/verifin/capture/`：
  - `PaymentBillParser.kt`：微信/支付宝支付成功页与动账通知本地解析、密码页/历史账单详情页阻断、60 秒同金额指纹去重。
  - `PaymentAccessibilityService.kt`：白名单包名（`com.tencent.mm`、`com.eg.android.AlipayGphone`）350ms 防抖采集，跳过密码控件与普通非支付页面。
  - `PaymentNotificationListenerService.kt`：白名单通知兜底采集与 `requestRebind` 断连重连。
  - `DynamicIslandOverlay.kt`：顶部灵动岛悬浮胶囊（紧凑态一键确认/忽略，展开态快切收支/分类/账户与跳转详情编辑）。
  - `CaptureDiagnosticsStore.kt`：环形保存最近 20 条抓取与匹配诊断日志。
  - `AutoCaptureRuntime.kt`：挂载于单例 `LedgerRuntime`（通道 `verifin/auto_capture`），与前台共享 `VeriFinController` 写账。
- **Flutter 层**：`lib/app/auto_capture_bridge.dart`（桥接与 `AutoCaptureCoordinator`）、`lib/pages/auto_capture_settings_page.dart`（设置、模拟弹窗、4 盏权限状态灯、OriginOS 保活指引、诊断日志）。

## 验收

- 分享图片或文本后检查草稿内容，确认保存后检查账本。
- 测试外部 Intent 在冷启动和前台状态下打开草稿。
- 空白图片、非账单文本和识别失败时显示相应提示。
- Muse 明细验证新增、重复提交、修正、断网重试与后台同步。
- 自动识账验证：模拟支付弹窗确认/忽略/超时不落账、展开切换分类与账户、跳转详情编辑、微信与支付宝真实付款识别与 60 秒去重、抓取诊断日志可见。
