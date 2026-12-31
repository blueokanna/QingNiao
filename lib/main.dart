import 'package:qingniao/l10n/app_strings.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'app.dart';
import 'app/app_settings.dart';
import 'design/bundled_fonts.dart';
import 'messaging/message_repository.dart';
import 'src/rust/frb_generated.dart';
import 'aurora/aurora_starfield.dart';

Future<void> main() async {
  final binding = WidgetsFlutterBinding.ensureInitialized();
  PaintingBinding.instance.imageCache
    ..maximumSizeBytes = 16 * 1024 * 1024
    ..maximumSize = 48;
  BundledFonts.registerLicenses();
  final edgeToEdge = SystemChrome.setEnabledSystemUIMode(
    SystemUiMode.edgeToEdge,
  );
  final dark = binding.platformDispatcher.platformBrightness == Brightness.dark;
  SystemChrome.setSystemUIOverlayStyle(
    (dark ? SystemUiOverlayStyle.light : SystemUiOverlayStyle.dark).copyWith(
      statusBarColor: Colors.transparent,
      systemNavigationBarColor: Colors.transparent,
    ),
  );

  const repository = MessageRepository();
  final engine = _initializeEngine();
  final settings = await AppSettings.load(repository);
  final language = settings.localeCode == 'system'
      ? AppStrings.resolve(
          binding.platformDispatcher.locales,
          AppStrings.locales,
        ).languageCode
      : settings.localeCode;
  await Future.wait([
    edgeToEdge,
    AppStrings.initialize(initialLanguage: language),
    engine.then((_) => _initializeStars(settings.starfieldSeed)),
  ]);
  runApp(QingniaoApp(repository: repository, settings: settings));
}

Future<void> _initializeEngine() async {
  try {
    await RustLib.init();
  } catch (error, stack) {
    debugPrint(tr("Rust engine unavailable: {p0}\n{p1}", [error, stack]));
  }
}

Future<void> _initializeStars(int seed) async {
  try {
    await AuroraStarfield.initialize(seed: seed);
  } catch (error) {
    debugPrint('Starfield resources unavailable: ${error.runtimeType}');
  }
}
