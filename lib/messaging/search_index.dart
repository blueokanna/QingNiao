import '../src/rust/api/engine.dart';

typedef SearchPageReader = Future<Map<String, dynamic>> Function(
  Map<String, dynamic> cursor,
);

/// Serializes writes to the process search index, including teardown while a
/// provider query or a Rust call is still in flight. No provider cursor is held
/// across calls and each channel payload is dropped before fetching the next.
class SearchIndex {
  SearchIndex({required this.replace, required this.append});

  final Future<int> Function(List<SearchDoc>) replace;
  final Future<int> Function(List<SearchDoc>) append;
  Future<void> _idle = Future.value();
  int _generation = 0;
  bool _allocated = false;

  Future<int> rebuild(SearchPageReader read) {
    final generation = ++_generation;
    final result = _idle.then((_) => _build(read, generation));
    _idle = result.then<void>((_) {}, onError: (Object _) {});
    return result;
  }

  Future<void> release() {
    _generation++;
    return _idle = _idle.then((_) => _clear());
  }

  Future<void> _clear() async {
    if (!_allocated) return;
    try {
      await replace(const []);
      _allocated = false;
    } catch (_) {
      // A detached native engine must not break lifecycle callbacks.
    }
  }

  Future<int> _build(SearchPageReader read, int generation) async {
    var indexed = 0;
    var complete = false;
    try {
      for (final mms in [false, true]) {
        var remaining = mms ? 5000 : 50000;
        int? beforeDate;
        int? beforeId;
        while (remaining > 0 && indexed < 50000) {
          if (generation != _generation) return 0;
          final page = await read({
            'mms': mms,
            'limit': remaining.clamp(1, 50000 - indexed),
            'beforeDate': ?beforeDate,
            'beforeId': ?beforeId,
          });
          if (generation != _generation) return 0;
          final docs = [
            for (final row in (page['rows'] as List).cast<List>())
              SearchDoc(
                id: row[0] as int,
                threadId: row[1] as int,
                address: row[2] as String,
                body: row[3] as String,
                date: row[4] as int,
                read: row[5] as bool,
              ),
          ];
          if (docs.isEmpty) break;
          _allocated = true;
          final count = await (indexed == 0 ? replace(docs) : append(docs));
          if (count != indexed + docs.length) {
            throw StateError('Search index changed during rebuild');
          }
          indexed = count;
          remaining -= docs.length;
          final date = page['beforeDate'] as int?;
          if (date == null) break;
          final id = page['beforeId'] as int;
          if (beforeDate != null &&
              (date > beforeDate || (date == beforeDate && id >= beforeId!))) {
            throw StateError('Search cursor did not advance');
          }
          beforeDate = date;
          beforeId = id;
        }
      }
      complete = generation == _generation && indexed > 0;
      return complete ? indexed : 0;
    } finally {
      if (!complete) await _clear();
    }
  }
}
