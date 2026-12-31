import 'dart:async';
import 'dart:math' show min;

import 'package:flutter_test/flutter_test.dart';
import 'package:qingniao/messaging/search_index.dart';
import 'package:qingniao/src/rust/api/engine.dart';

void main() {
  late SearchIndex index;
  final stored = <SearchDoc>[];
  Map<String, dynamic> page(int id, {bool more = false}) => {
    'rows': [
      [id, 20, '10000', 'text $id', 78, false],
    ],
    if (more) 'beforeDate': 78,
    if (more) 'beforeId': id,
  };

  setUp(() {
    stored.clear();
    index = SearchIndex(
      replace: (docs) async {
        stored
          ..clear()
          ..addAll(docs);
        return stored.length;
      },
      append: (docs) async {
        stored.addAll(docs);
        return stored.length;
      },
    );
  });

  test(
    'A rebuild streams one page at a time with separate SMS and MMS cursors',
    () async {
      final count = await index.rebuild((key) async {
        if (key['mms'] == true) {
          expect(key.containsKey('beforeId'), isFalse);
          expect(key['limit'], 5000);
          return page(-4);
        }
        if (key['beforeId'] == null) return page(4, more: true);
        expect(stored.single.id, 4);
        expect(key['beforeId'], 4);
        expect(key['beforeDate'], 78);
        return page(3);
      });
      expect(count, 3);
      expect(stored.map((item) => item.id), [4, 3, -4]);
      await index.rebuild((_) async => {'rows': []});
      expect(stored, isEmpty);
    },
  );

  test(
    'Memory pressure cancels an in-flight provider read before appending',
    () async {
      final reading = Completer<void>();
      final resume = Completer<void>();
      final build = index.rebuild((key) async {
        if (key['beforeId'] == null) return page(8, more: true);
        reading.complete();
        await resume.future;
        return page(7);
      });
      await reading.future;
      final cleared = index.release();
      resume.complete();
      expect(await build, 0);
      await cleared;
      expect(stored, isEmpty);
    },
  );

  test(
    'An interrupted or nonadvancing query cannot leave a partial index',
    () async {
      await expectLater(
        index.rebuild((_) async => page(9, more: true)),
        throwsStateError,
      );
      expect(stored, isEmpty);
      await expectLater(
        index.rebuild((key) async {
          if (key['mms'] == true) throw StateError('MMS unavailable');
          return page(9);
        }),
        throwsStateError,
      );
      expect(stored, isEmpty);
      expect(
        await index.rebuild(
          (key) async => key['mms'] == true ? page(-3) : {'rows': []},
        ),
        1,
      );
      expect(stored.single.id, -3);
    },
  );

  test('SMS and MMS pages respect both document limits', () async {
    for (final smsCount in [50000, 49999, 45000, 200]) {
      var sms = 0;
      var mms = 0;
      final count = await index.rebuild((cursor) async {
        final multimedia = cursor['mms'] == true;
        final remaining = 50000 - sms - mms;
        final limit = cursor['limit'] as int;
        expect(limit, greaterThan(0));
        expect(limit, lessThanOrEqualTo(remaining));
        if (multimedia) expect(limit, lessThanOrEqualTo(5000 - mms));
        final offset = multimedia ? mms : sms;
        final available = (multimedia ? 6000 : smsCount) - offset;
        final length = min(available, min(limit, 384));
        final rows = [
          for (var i = 0; i < length; i++)
            [
              (multimedia ? -1 : 1) * (60000 - offset - i),
              1,
              'a',
              'b',
              1,
              false,
            ],
        ];
        if (multimedia) {
          mms += length;
        } else {
          sms += length;
        }
        return {
          'rows': rows,
          if (available > length) ...{
            'beforeDate': 1,
            'beforeId': 60000 - offset - length + 1,
          },
        };
      });
      expect(sms, smsCount);
      expect(mms, (50000 - smsCount).clamp(0, 5000));
      expect(count, sms + mms);
      expect(stored.length, count);
    }
  });

  test('A new query waits for a cancelled native append to clear', () async {
    final started = Completer<void>();
    final finish = Completer<void>();
    final writes = <List<int>>[];
    index = SearchIndex(
      replace: (docs) async {
        writes.add(docs.map((doc) => doc.id).toList());
        return docs.length;
      },
      append: (docs) async {
        started.complete();
        await finish.future;
        writes.add(docs.map((doc) => doc.id).toList());
        return 2;
      },
    );
    final old = index.rebuild((cursor) async {
      return cursor['beforeId'] == null ? page(8, more: true) : page(7);
    });
    await started.future;
    final clear = index.release();
    final latest = index.rebuild((cursor) async {
      return cursor['mms'] == true ? {'rows': []} : page(9);
    });
    finish.complete();
    expect(await old, 0);
    await clear;
    expect(await latest, 1);
    expect(writes, [
      [8],
      [7],
      <int>[],
      [9],
    ]);
  });
}
