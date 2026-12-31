import 'dart:math' as math;

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:qingniao/app.dart';
import 'package:qingniao/app/app_settings.dart';
import 'package:qingniao/aurora/aurora_engine.dart';
import 'package:qingniao/aurora/aurora_theme.dart';
import 'package:qingniao/aurora/aurora_widgets.dart';
import 'package:qingniao/l10n/app_strings.dart';

import 'support/fixture_message_repository.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  setUpAll(AppStrings.initialize);

  test('Material controls have distinct pressed states in light and dark', () {
    for (final brightness in Brightness.values) {
      final theme = buildAuroraTheme(
        brightness: brightness,
        appearance: const AuroraAppearance(),
      );
      for (final style in [
        theme.filledButtonTheme.style,
        theme.outlinedButtonTheme.style,
        theme.textButtonTheme.style,
        theme.iconButtonTheme.style,
      ]) {
        final shape = style!.shape!;
        expect(shape.resolve({}), isNot(shape.resolve({WidgetState.pressed})));
      }
    }
  });

  test(
    'All reference palettes maintain body text contrast in both directions',
    () {
      for (final brightness in Brightness.values) {
        for (final seed in AuroraPalettes.seeds.values) {
          final theme = buildAuroraTheme(
            brightness: brightness,
            appearance: AuroraAppearance(seed: seed),
          );
          final colors = theme.extension<AuroraColors>()!;
          final selected = {WidgetState.selected};
          for (final (fill, text) in [
            (colors.incomingBubble, colors.incomingText),
            (colors.outgoingBubble, colors.outgoingText),
            (theme.colorScheme.primary, theme.colorScheme.onPrimary),
            (
              theme.switchTheme.thumbColor!.resolve(selected)!,
              theme.switchTheme.thumbIcon!.resolve(selected)!.color!,
            ),
            for (final style in [
              theme.textButtonTheme.style!,
              theme.outlinedButtonTheme.style!,
            ])
              (
                theme.colorScheme.surfaceContainerLow,
                style.foregroundColor!.resolve({})!,
              ),
          ]) {
            final a = fill.computeLuminance();
            final b = text.computeLuminance();
            expect(
              (math.max(a, b) + .05) / (math.min(a, b) + .05),
              greaterThanOrEqualTo(4.5),
              reason: '$brightness $seed $fill $text',
            );
          }
        }
      }
    },
  );

  for (final language in ['en', 'ar', 'zh']) {
    testWidgets('Wide rail, narrow navigation and large text in $language', (
      tester,
    ) async {
      tester.view.devicePixelRatio = 1;
      tester.view.physicalSize = const Size(1040, 640);
      tester.platformDispatcher.textScaleFactorTestValue = 1.6;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);
      addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
      final settings = AppSettings()
        ..localeCode = language
        ..motionLevel = AuroraMotionLevel.reduced;
      await tester.pumpWidget(
        QingniaoApp(repository: FixtureMessageRepository(), settings: settings),
      );
      await tester.pumpAndSettle();
      expect(find.byType(NavigationRail), findsOneWidget);
      expect(find.byType(NavigationBar), findsNothing);
      await tester.tap(find.byIcon(Icons.tune_rounded).last);
      await tester.pumpAndSettle();
      expect(find.byType(AuroraSettingTile), findsWidgets);
      tester.view.physicalSize = const Size(340, 680);
      await tester.pumpAndSettle();
      expect(find.byType(NavigationRail), findsNothing);
      expect(
        tester.widget<NavigationBar>(find.byType(NavigationBar)).selectedIndex,
        2,
      );
      expect(tester.takeException(), isNull);
      await tester.pumpWidget(const SizedBox());
      settings.dispose();
    });
  }
}
