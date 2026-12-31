import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:qingniao/l10n/app_strings.dart';
import 'package:qingniao/messaging/message_repository.dart';
import 'package:qingniao/settings/device_compatibility_screen.dart';

class _Diagnostics extends MessageRepository {
  bool holdsRole = true;
  bool canReceive = true;
  bool journalAvailable = true;
  int retries = 0;
  int appSettings = 0;

  @override
  Future<bool> requestBatteryUnrestricted() async => false;

  @override
  Future<T?> invoke<T>(String method, [MessageRecord? arguments]) async {
    if (method == 'appSettings') {
      appSettings++;
      return null;
    }
    if (method == 'retryIncomingSms') retries++;
    final result = switch (method) {
      'deviceDiagnostics' => {'manufacturer': 'OnePlus', 'sdk': 37},
      'access' => {
        'defaultApp': holdsRole,
        'readSms': true,
        'receiveSms': canReceive,
        'sendSms': true,
      },
      'notificationCapabilities' => <String, dynamic>{},
      'incomingSmsStatus' when !journalAvailable => throw StateError('busy'),
      'incomingSmsStatus' || 'retryIncomingSms' => {
        'pending': retries == 0 ? 1 : 0,
        'lastStopAt': 1769000000000,
        'receivedAt': 1770000000000,
        'completedAt': 1770000000001,
        'alert': retries == 0 ? 'DISABLED' : 'POSTED',
      },
      _ => throw UnsupportedError(method),
    };
    return result as T;
  }
}

void main() {
  setUpAll(AppStrings.initialize);

  Future<void> show(
    WidgetTester tester,
    _Diagnostics repository, {
    String language = 'en',
    bool large = false,
  }) async {
    AppStrings.language = language;
    addTearDown(() => AppStrings.language = 'en');
    tester.view.physicalSize = large
        ? const Size(360, 740)
        : const Size(420, 1600);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    await tester.pumpWidget(
      MaterialApp(
        builder: (context, child) => MediaQuery(
          data: MediaQuery.of(context)
              .copyWith(textScaler: TextScaler.linear(large ? 2 : 1)),
          child: Directionality(
            textDirection: language == 'ar'
                ? TextDirection.rtl
                : TextDirection.ltr,
            child: child!,
          ),
        ),
        home: DeviceCompatibilityScreen(repository: repository),
      ),
    );
    await tester.pumpAndSettle();
  }

  testWidgets('a pending receipt can be retried and the result is refreshed', (
    tester,
  ) async {
    final repository = _Diagnostics();
    await show(tester, repository);
    expect(find.text('SMS waiting to be saved: 1'), findsOneWidget);
    expect(find.text('Last recorded app stop'), findsOneWidget);
    expect(
      find.textContaining(' · Notifications are not allowed'),
      findsOneWidget,
    );
    await tester.tap(find.text('Retry'));
    await tester.pumpAndSettle();
    expect(repository.retries, 1);
    expect(find.text('Retry'), findsNothing);
    expect(
      find.textContaining('Notification submitted to Android'),
      findsOneWidget,
    );
  });

  testWidgets('role loss leaves the setup action and disables recovery', (
    tester,
  ) async {
    await show(tester, _Diagnostics()..holdsRole = false);
    expect(find.text('Set as default SMS app'), findsOneWidget);
    expect(find.text('SMS waiting to be saved: 1'), findsOneWidget);
    expect(find.text('Retry'), findsNothing);
  });

  testWidgets('journal failure does not hide Android settings', (tester) async {
    await show(tester, _Diagnostics()..journalAvailable = false);
    expect(find.text('Default SMS role'), findsOneWidget);
    expect(find.text('Notification permission'), findsOneWidget);
    expect(find.text('No recent record'), findsNothing);
    expect(find.text('Retry'), findsNothing);
  });

  testWidgets('missing battery settings fall back to App info', (tester) async {
    final repository = _Diagnostics();
    await show(tester, repository);
    final battery = find.text('Battery optimization exemption');
    await tester.scrollUntilVisible(battery, 300);
    await tester.pumpAndSettle();
    await tester.tap(battery);
    await tester.pumpAndSettle();
    expect(repository.appSettings, 1);
  });

  testWidgets('returning from Android settings refreshes the permission gate', (
    tester,
  ) async {
    final repository = _Diagnostics()..canReceive = false;
    await show(tester, repository);
    expect(find.text('SMS access needs attention'), findsOneWidget);
    expect(find.text('Retry'), findsNothing);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    repository.canReceive = true;
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pumpAndSettle();
    expect(find.text('SMS access needs attention'), findsNothing);
    expect(find.text('Retry'), findsOneWidget);
    expect(repository.retries, 0);
  });

  for (final language in ['zh', 'ar']) {
    testWidgets('retry remains accessible with large $language text', (
      tester,
    ) async {
      final repository = _Diagnostics();
      await show(tester, repository, language: language, large: true);
      final retry = find.text(tr('Retry'));
      await tester.scrollUntilVisible(retry, 350);
      await tester.pumpAndSettle();
      await tester.tap(retry);
      await tester.pumpAndSettle();
      expect(repository.retries, 1);
      expect(retry, findsNothing);
      expect(tester.takeException(), isNull);
    });
  }
}
