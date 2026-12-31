import 'package:flutter/material.dart';

import '../aurora/aurora_shapes.dart';
import '../aurora/aurora_theme.dart';

abstract final class MessageMotion {
  static const duration = Duration(milliseconds: 360);
  static const curve = Curves.easeInOutCubicEmphasized;
  static Duration of(BuildContext context) =>
      MediaQuery.disableAnimationsOf(context) ? Duration.zero : duration;
}

class MessageRoute<T> extends MaterialPageRoute<T> {
  MessageRoute({required super.builder});
  @override
  Duration get transitionDuration => MessageMotion.duration;
  @override
  Duration get reverseTransitionDuration => MessageMotion.duration;
}

ThemeData messageTheme(Brightness brightness) => buildAuroraTheme(
  brightness: brightness,
  appearance: const AuroraAppearance(),
);

class MessagePageTransition extends PageTransitionsBuilder {
  const MessagePageTransition();
  @override
  Widget buildTransitions<T>(
    PageRoute<T> route,
    BuildContext context,
    Animation<double> animation,
    Animation<double> secondaryAnimation,
    Widget child,
  ) {
    if (MediaQuery.disableAnimationsOf(context)) return child;
    final progress = animation.drive(CurveTween(curve: MessageMotion.curve));
    return FadeTransition(
      opacity: progress,
      child: SlideTransition(
        position: progress.drive(
          Tween(begin: const Offset(0, .035), end: Offset.zero),
        ),
        child: child,
      ),
    );
  }
}

class SenderAvatar extends StatelessWidget {
  const SenderAvatar({super.key, required this.address, this.size = 52});
  final String address;
  final double size;
  @override
  Widget build(BuildContext context) => AuroraAvatar(seed: address, size: size);
}

String messageTime(int milliseconds) {
  final date = DateTime.fromMillisecondsSinceEpoch(milliseconds);
  final now = DateTime.now();
  if (date.year == now.year && date.month == now.month && date.day == now.day) {
    return '${date.hour.toString().padLeft(2, '0')}:${date.minute.toString().padLeft(2, '0')}';
  }
  return '${date.year == now.year ? '' : '${date.year}/'}${date.month}/${date.day}';
}
