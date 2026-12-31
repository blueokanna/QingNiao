import 'package:qingniao/l10n/app_strings.dart';

import 'dart:math' as math;

import 'package:characters/characters.dart';

import 'package:intl/intl.dart';

abstract final class MessageFormat {
  static String time(int millis) =>
      DateFormat.jm(AppStrings.language)
          .format(DateTime.fromMillisecondsSinceEpoch(millis));
  static String inboxTime(int millis) {
    final date = DateTime.fromMillisecondsSinceEpoch(millis);
    final now = DateTime.now();
    if (_sameDay(date, now)) return time(millis);
    if (_sameDay(date, DateTime(now.year, now.month, now.day - 1))) {
      return tr('Yesterday');
    }
    return (date.year == now.year
            ? DateFormat.MMMd(AppStrings.language)
            : DateFormat.yMMMd(AppStrings.language))
        .format(date);
  }

  static String todayLabel() =>
      DateFormat.MMMEd(AppStrings.language).format(DateTime.now());
  static String dayLabel(int millis) {
    final date = DateTime.fromMillisecondsSinceEpoch(millis);
    final now = DateTime.now();
    if (_sameDay(date, now)) return tr('Today');
    if (_sameDay(date, DateTime(now.year, now.month, now.day - 1))) {
      return tr('Yesterday');
    }
    return DateFormat.yMMMd(AppStrings.language).format(date);
  }

  static String dateTime(int millis) =>
      DateFormat.MMMd(AppStrings.language)
          .add_jm()
          .format(DateTime.fromMillisecondsSinceEpoch(millis));
  static String fullDate(int millis) =>
      DateFormat.yMMMd(AppStrings.language)
          .add_jm()
          .format(DateTime.fromMillisecondsSinceEpoch(millis));

  static String duration(int millis) {
    if (millis < 1000) return tr("Just now");
    final seconds = millis ~/ 1000;
    if (seconds < 60) return tr("Seconds ago: {p0}", [seconds]);
    final minutes = seconds ~/ 60;
    if (minutes < 60) return tr("Minutes ago: {p0}", [minutes]);
    final hours = minutes ~/ 60;
    if (hours < 24) return tr("Hours ago: {p0}", [hours]);
    return tr("Days ago: {p0}", [hours ~/ 24]);
  }

  static String phone(String address) => address;

  static String outgoingBody(String input, String signature) {
    final body = input.trim();
    final suffix = signature.trim();
    return body.isEmpty || suffix.isEmpty ? body : '$body\n\n$suffix';
  }

  static String initials(String value) {
    final trimmed = value.trim();
    if (trimmed.isEmpty) return '?';
    return trimmed.characters.first.toUpperCase();
  }

  static String bytes(int value) {
    if (value <= 0) return '0 B';
    if (value < 1024) return '$value B';
    if (value < 1024 * 1024) return '${(value / 1024).toStringAsFixed(0)} KB';
    return '${(value / 1024 / 1024).toStringAsFixed(1)} MB';
  }

  static final _gsmExtended = '^{}\\[~]|€\f'.codeUnits.toSet();
  static final _gsmAccents = '¤£¥èéùìòÇØøÅåΔΦΓΛΩΠΨΣΘΞÆæßÉ¡ÄÖÑÜ§¿äöñüà'.codeUnits
      .toSet();

  static SegmentInfo segment(String body) {
    var septets = 0;
    var parts = 1;
    var free = 153;
    for (var i = 0; i < body.length; i++) {
      final unit = body.codeUnitAt(i);
      final extended = _gsmExtended.contains(unit);
      if (!extended &&
          unit != 10 &&
          unit != 13 &&
          !(unit >= 32 && unit <= 126 && unit != 96) &&
          !_gsmAccents.contains(unit)) {
        return _unicodeSegments(body);
      }
      // An escape and its extension character must stay in the same part.
      final cost = extended ? 2 : 1;
      if (cost > free) {
        parts++;
        free = 153;
      }
      free -= cost;
      septets += cost;
    }
    final single = septets <= 160;
    return SegmentInfo(
      encoding: 'GSM-7',
      segments: body.isEmpty
          ? 0
          : single
          ? 1
          : parts,
      length: body.length,
      remaining: single ? 160 - septets : free,
      perSegment: single ? 160 : 153,
    );
  }

  static SegmentInfo _unicodeSegments(String body) {
    final per = body.length <= 70 ? 70 : 67;
    var parts = 1;
    var start = 0;
    while (start + per < body.length) {
      start += per;
      // Android moves a split supplementary character to the next message.
      if (body.codeUnitAt(start - 1) & 0xfc00 == 0xd800 &&
          body.codeUnitAt(start) & 0xfc00 == 0xdc00) {
        start--;
      }
      parts++;
    }
    return SegmentInfo(
      encoding: 'UCS-2',
      segments: parts,
      length: body.length,
      remaining: per - (body.length - start),
      perSegment: per,
    );
  }

  static String truncate(String value, int max) {
    if (value.runes.length <= max) return value;
    return '${String.fromCharCodes(value.runes.take(max))}…';
  }

  static String normalizeNumber(String value) {
    final number = value.replaceAll(RegExp(r'[^0-9+]'), '');
    return number.startsWith('00') ? '+${number.substring(2)}' : number;
  }

  static bool _sameDay(DateTime a, DateTime b) =>
      a.year == b.year && a.month == b.month && a.day == b.day;

  static int stableHash(String value) {
    var hash = 0;
    for (final unit in value.codeUnits) {
      hash = (hash * 31 + unit) & 0x7fffffff;
    }
    return hash;
  }

  static double clamp01(double value) => math.min(1, math.max(0, value));
}

class SegmentInfo {
  const SegmentInfo({
    required this.encoding,
    required this.segments,
    required this.length,
    required this.remaining,
    required this.perSegment,
  });

  final String encoding;
  final int segments;
  final int length;
  final int remaining;
  final int perSegment;

  String get label => tr("Segments: {p0} \u00b7 {p1} \u00b7 Remaining: {p2}", [
    segments,
    encoding,
    remaining,
  ]);
}
