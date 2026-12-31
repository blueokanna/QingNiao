import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:qingniao/app.dart';
import 'package:qingniao/app/app_settings.dart';
import 'package:qingniao/aurora/aurora_engine.dart';
import 'package:qingniao/l10n/app_strings.dart';

import 'support/fixture_message_repository.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test(
    'Lazy startup preserves legacy colors and the latest language choice',
    () async {
      await AppStrings.initialize(initialLanguage: 'fr');
      expect(AppStrings.language, 'fr');
      expect(await AppStrings.paletteKey('青碧'), 'PANTONE 3295 C');
      expect(AppStrings.language, 'fr');
      final pending = AppStrings.select('ar');
      await AppStrings.select('fr');
      await pending;
      expect(AppStrings.language, 'fr');
    },
  );

  testWidgets(
    'Switching catalogs updates inbox and navigation on a mounted app',
    (tester) async {
      await tester.runAsync(() => AppStrings.initialize(initialLanguage: 'en'));
      final settings = AppSettings()
        ..localeCode = 'en'
        ..motionLevel = AuroraMotionLevel.reduced;
      await tester.pumpWidget(
        QingniaoApp(repository: FixtureMessageRepository(), settings: settings),
      );
      await tester.pumpAndSettle();
      expect(find.text('Messages'), findsWidgets);
      for (final code in ['zh', 'ar', 'en']) {
        settings.setLocale(code);
        await tester.pump();
        await tester.runAsync(() async {
          for (
            var retry = 0;
            retry < 100 && AppStrings.language != code;
            retry++
          ) {
            await Future<void>.delayed(const Duration(milliseconds: 5));
          }
        });
        await tester.pumpAndSettle();
        expect(AppStrings.language, code);
        expect(find.text(tr('Messages')), findsWidgets);
        expect(find.text(tr('Settings')), findsWidgets);
        expect(
          Directionality.of(tester.element(find.byType(NavigationBar))),
          code == 'ar' ? TextDirection.rtl : TextDirection.ltr,
        );
      }
      await tester.pumpWidget(const SizedBox());
      settings.dispose();
    },
  );
}
