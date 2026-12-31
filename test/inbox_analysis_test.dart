import 'dart:io';

import 'package:flutter_rust_bridge/flutter_rust_bridge_for_generated.dart'
    show ExternalLibrary;
import 'package:flutter_test/flutter_test.dart';
import 'package:qingniao/messaging/message_repository.dart';
import 'package:qingniao/messaging/models.dart';
import 'package:qingniao/messaging/search_index.dart';
import 'package:qingniao/src/rust/api/engine.dart';
import 'package:qingniao/src/rust/frb_generated.dart';

void main() {
  final library = Platform.environment['QINGNIAO_RUST_TEST_LIBRARY'];
  setUpAll(() async {
    if (library != null) {
      await RustLib.init(externalLibrary: ExternalLibrary.open(library));
    }
  });

  test(
    'Rust analysis reuses unchanged rows and preserves IDs across pages',
    () async {
      final rows = List.generate(
        780,
        (i) => ThreadSummary(
          threadId: i,
          address: '10000',
          displayName: 'Test',
          preview: i == 385
              ? 'Your verification code is 458130.'
              : 'See you tomorrow.',
          date: i,
          unread: 1,
          latestId: 1000 + i,
          otp: i == 770 ? '123456' : null,
        ),
      );
      final updated = await const MessageRepository().analyzeThreads(rows);
      expect(updated.length, rows.length);
      expect(updated[0], same(rows[0]));
      expect(updated[385].otp, '458130');
      expect(updated[385].latestId, 1385);
      expect(updated[770].otp, isNull);
      expect(rows[770].otp, '123456');
      expect(updated.last, same(rows.last));
    },
    skip: library == null,
  );

  test(
    'The native search bridge appends pages and drops its documents on release',
    () async {
      final index = SearchIndex(
        replace: (docs) => indexMessages(docs: docs),
        append: (docs) => appendMessages(docs: docs),
      );
      addTearDown(index.release);
      final count = await index.rebuild((cursor) async {
        if (cursor['mms'] == true) return {'rows': []};
        final more = cursor['beforeId'] == null;
        return {
          'rows': [
            [more ? 2 : 1, 9, '10000', more ? 'recent' : 'woodlark', 10, false],
          ],
          if (more) 'beforeId': 2,
          if (more) 'beforeDate': 10,
        };
      });
      expect(count, 2);
      final hits = await searchMessages(query: 'woodlark unmatched', limit: 10);
      expect(hits.single.id, 1);
      await index.release();
      expect(await indexedCount(), 0);
    },
    skip: library == null,
  );
}
