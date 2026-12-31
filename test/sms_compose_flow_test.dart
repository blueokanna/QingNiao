import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:qingniao/app.dart';
import 'package:qingniao/app/app_settings.dart';
import 'package:qingniao/aurora/aurora_engine.dart';
import 'package:qingniao/l10n/app_strings.dart';
import 'package:qingniao/messaging/compose_screen.dart';
import 'package:qingniao/messaging/conversation_screen.dart';
import 'package:qingniao/messaging/models.dart';

import 'support/fixture_message_repository.dart';

class _SmsRepository extends FixtureMessageRepository {
  final events = StreamController<String>.broadcast();
  Map<String, dynamic> intent = {};
  final sent = <({String address, String body})>[];
  final multimedia =
      <({List<String> recipients, String body, String? attachment})>[];
  bool failSend = false;
  bool ready = true;
  int contactsPicked = 0;
  String? scheduledAddress;
  Completer<void>? draftGate;
  int? missingThread;
  Completer<void>? inboxGate;

  @override
  Future<List<ThreadSummary>> conversations({
    String query = '',
    String filter = 'all',
  }) async {
    final rows = await super.conversations(query: query, filter: filter);
    await inboxGate?.future;
    return rows.where((row) => row.threadId != missingThread).toList();
  }

  @override
  Stream<String> get changes => events.stream;

  @override
  Future<AccessState> access() async =>
      ready ? super.access() : const AccessState();

  @override
  Future<Map<String, dynamic>> launchIntent() async {
    final next = intent;
    intent = {};
    return next;
  }

  @override
  Future<int?> send({
    required String address,
    required String body,
    int? subscriptionId,
  }) async {
    if (failSend) {
      throw PlatformException(code: 'failed', message: 'No service');
    }
    sent.add((address: address, body: body));
    return 123;
  }

  @override
  Future<int?> sendMms({
    required List<String> recipients,
    required String body,
    int? subscriptionId,
    String? attachment,
  }) async {
    multimedia.add((
      recipients: recipients,
      body: body,
      attachment: attachment,
    ));
    return 456;
  }

  @override
  Future<ContactChoice?> pickContact() async {
    contactsPicked++;
    return super.pickContact();
  }

  @override
  Future<int> schedule({
    required String address,
    required String body,
    required int at,
    int? subscriptionId,
  }) async {
    scheduledAddress = address;
    return 1;
  }

  @override
  Future<void> saveDraft(String address, String body) async {
    await draftGate?.future;
    return super.saveDraft(address, body);
  }
}

void main() {
  setUpAll(AppStrings.initialize);
  setUp(() => AppStrings.language = 'en');

  Future<void> mount(
    WidgetTester tester,
    _SmsRepository repository, {
    String signature = '',
  }) async {
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    final settings = AppSettings()
      ..localeCode = 'en'
      ..signature = signature
      ..motionLevel = AuroraMotionLevel.reduced;
    await tester.pumpWidget(
      QingniaoApp(repository: repository, settings: settings),
    );
    await tester.pumpAndSettle();
    addTearDown(() async {
      await tester.pumpWidget(const SizedBox());
      settings.dispose();
      await repository.events.close();
    });
  }

  Finder editor(String hint) => find.byWidgetPredicate(
    (widget) => widget is TextField && widget.decoration?.hintText == hint,
  );

  testWidgets('Typed unsaved number sends without submitting phone keyboard', (
    tester,
  ) async {
    final repository = _SmsRepository();
    await mount(tester, repository);
    await tester.tap(find.byType(FloatingActionButton));
    await tester.pumpAndSettle();
    await tester.enterText(editor('Number'), '+86 13800138000');
    await tester.enterText(editor('Write a message…'), 'Hello unsaved number');
    await tester.tap(find.byTooltip('Send'));
    await tester.pumpAndSettle();
    expect(repository.sent, [
      (address: '+86 13800138000', body: 'Hello unsaved number'),
    ]);
    expect(repository.contactsPicked, 0);
    expect(find.byType(ComposeScreen), findsNothing);
  });

  testWidgets('Failed submission retains body and allows retry', (
    tester,
  ) async {
    final repository = _SmsRepository()..failSend = true;
    await mount(tester, repository);
    await tester.tap(find.byType(FloatingActionButton));
    await tester.pumpAndSettle();
    await tester.enterText(editor('Number'), '10086');
    await tester.enterText(editor('Write a message…'), 'Retry this');
    await tester.tap(find.byTooltip('Send'));
    await tester.pumpAndSettle();
    expect(find.text('No service'), findsOneWidget);
    expect(find.text('Retry this'), findsOneWidget);
    repository.failSend = false;
    await tester.tap(find.byTooltip('Send'));
    await tester.pumpAndSettle();
    expect(repository.sent.single, (address: '10086', body: 'Retry this'));
  });

  testWidgets('Live SMS count includes the exact outgoing signature', (
    tester,
  ) async {
    final repository = _SmsRepository()
      ..intent = {
        'compose': true,
        'recipients': ['12345'],
      };
    await mount(tester, repository, signature: ' 青鸟 ');
    final body = 'a' * 66;
    await tester.enterText(editor('Write a message…'), ' $body ');
    await tester.pump();
    expect(find.text('Segments: 1 · UCS-2 · Remaining: 0'), findsOneWidget);
    await tester.enterText(editor('Write a message…'), '${body}b');
    await tester.pump();
    expect(find.text('Segments: 2 · UCS-2 · Remaining: 63'), findsOneWidget);
    await tester.tap(find.byTooltip('Send'));
    await tester.pumpAndSettle();
    expect(repository.sent.single.body, '${body}b\n\n青鸟');
  });

  testWidgets(
    'Pending second number switches to MMS and preserves both recipients',
    (tester) async {
      final repository = _SmsRepository()
        ..intent = {
          'compose': true,
          'recipients': ['12345'],
          'body': 'Meeting',
        };
      await mount(tester, repository);
      await tester.enterText(editor('Number'), '54321');
      await tester.pump();
      expect(find.text('MMS'), findsOneWidget);
      expect(find.byTooltip('Schedule message'), findsNothing);
      await tester.enterText(editor('Number'), '');
      await tester.pump();
      expect(find.byTooltip('Schedule message'), findsOneWidget);
      await tester.enterText(editor('Number'), '54321');
      await tester.pump();
      await tester.tap(find.byTooltip('Send'));
      await tester.pumpAndSettle();
      expect(repository.sent, isEmpty);
      expect(repository.multimedia.single.recipients, ['12345', '54321']);
    },
  );

  testWidgets(
    'Conversation sends an attachment without adding a signature or SMS text',
    (tester) async {
      final repository = _SmsRepository()..intent = {'address': '95588'};
      await mount(tester, repository, signature: 'Blue');
      await tester.tap(find.byTooltip('Add attachment'));
      await tester.pumpAndSettle();
      expect(find.text('MMS'), findsOneWidget);
      expect(find.byTooltip('Schedule message'), findsNothing);
      await tester.tap(find.byTooltip('Send'));
      await tester.pumpAndSettle();
      expect(repository.sent, isEmpty);
      expect(repository.multimedia.single.recipients, ['95588']);
      expect(repository.multimedia.single.body, isEmpty);
      expect(repository.multimedia.single.attachment, 'demo://image');
      expect(find.byTooltip('Schedule message'), findsOneWidget);
    },
  );

  testWidgets(
    'An alert arriving before focus waits for the new conversation on resume',
    (tester) async {
      final repository = _SmsRepository()..missingThread = 4;
      await mount(tester, repository);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
      final gate = Completer<void>();
      repository
        ..missingThread = null
        ..inboxGate = gate
        ..intent = {'address': '+86 138 0000 1234', 'threadId': 4};
      repository.events.add('intent');
      await tester.pumpAndSettle();
      expect(find.byType(ConversationScreen), findsNothing);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pump();
      expect(find.byType(ConversationScreen), findsNothing);
      gate.complete();
      await tester.pumpAndSettle();
      final screen = tester.widget<ConversationScreen>(
        find.byType(ConversationScreen),
      );
      expect(screen.thread.threadId, 4);
      expect(find.byType(ComposeScreen), findsNothing);
    },
  );

  testWidgets(
    'Losing focus during an alert lookup defers navigation until resume',
    (tester) async {
      final repository = _SmsRepository();
      await mount(tester, repository);
      final gate = Completer<void>();
      repository
        ..inboxGate = gate
        ..intent = {'address': '95338', 'threadId': 2};
      repository.events.add('intent');
      await tester.pumpAndSettle();
      expect(repository.intent, isEmpty);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
      gate.complete();
      await tester.pumpAndSettle();
      expect(find.byType(ConversationScreen), findsNothing);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pumpAndSettle();
      final page = tester.widget<ConversationScreen>(
        find.byType(ConversationScreen),
      );
      expect(page.thread.threadId, 2);
    },
  );

  testWidgets('The latest notification wins while focus is returning', (
    tester,
  ) async {
    final repository = _SmsRepository();
    await mount(tester, repository);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    repository.intent = {'address': '95588', 'threadId': 1};
    repository.events.add('intent');
    await tester.pumpAndSettle();
    repository.intent = {'address': '95338', 'threadId': 2};
    repository.events.add('intent');
    await tester.pumpAndSettle();
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pumpAndSettle();
    final page = tester.widget<ConversationScreen>(
      find.byType(ConversationScreen, skipOffstage: false),
    );
    expect(page.thread.threadId, 2);
  });

  testWidgets(
    'A direct message opens its own thread even when the sender is in a newer group',
    (tester) async {
      final repository = _SmsRepository()
        ..intent = {'address': '+86 138 0000 1234'};
      await mount(tester, repository);
      final page = tester.widget<ConversationScreen>(
        find.byType(ConversationScreen),
      );
      expect(page.thread.threadId, 4);
      expect(page.thread.isGroup, isFalse);
    },
  );

  testWidgets(
    'An explicit group notification keeps replies and drafts inside the group',
    (tester) async {
      final repository = _SmsRepository()
        ..intent = {'address': '+86 138 0000 1234', 'threadId': 5};
      final group = (await repository.conversations()).firstWhere(
        (t) => t.threadId == 5,
      );
      await repository.saveDraft(group.address, 'Private draft');
      await mount(tester, repository);
      expect(find.text('Private draft'), findsNothing);
      expect(find.text('Recipients: 3'), findsOneWidget);
      expect(find.byTooltip('Schedule message'), findsNothing);
      await tester.enterText(editor('Write a message…'), 'For everyone');
      await tester.pump();
      await tester.tap(find.byTooltip('Send'));
      await tester.pumpAndSettle();
      expect(repository.sent, isEmpty);
      expect(repository.multimedia.single.recipients, group.recipients);
      expect(await repository.draft(group.address), 'Private draft');
    },
  );

  testWidgets(
    'Scheduling commits a typed number before opening the date picker',
    (tester) async {
      final repository = _SmsRepository();
      await mount(tester, repository);
      await tester.tap(find.byType(FloatingActionButton));
      await tester.pumpAndSettle();
      await tester.enterText(editor('Number'), '10086');
      await tester.enterText(editor('Write a message…'), 'Later');
      await tester.tap(find.byTooltip('Schedule message'));
      await tester.pumpAndSettle();
      expect(find.byType(DatePickerDialog), findsOneWidget);
      await tester.tap(find.text('Cancel'));
      await tester.pumpAndSettle();
    },
  );

  testWidgets(
    'Cold launch preserves body even when the recipient has a thread',
    (tester) async {
      final repository = _SmsRepository();
      final address = (await repository.conversations()).first.address;
      repository.intent = {
        'compose': true,
        'recipients': [address],
        'address': address,
        'body': 'External message\nSecond line',
      };
      await mount(tester, repository);
      expect(find.byType(ComposeScreen), findsOneWidget);
      expect(find.byType(ConversationScreen), findsNothing);
      expect(find.text('External message\nSecond line'), findsOneWidget);
      expect(find.text(address), findsOneWidget);
      expect(repository.sent, isEmpty);
    },
  );

  testWidgets('Body-only request survives missing SMS permissions', (
    tester,
  ) async {
    final repository = _SmsRepository()
      ..ready = false
      ..intent = {
        'compose': true,
        'recipients': <String>[],
        'body': 'Shared text',
      };
    await mount(tester, repository);
    expect(find.byType(ComposeScreen), findsOneWidget);
    expect(find.text('Shared text'), findsOneWidget);
    expect(repository.sent, isEmpty);
  });

  testWidgets('Warm launch opens and prefills a fresh composer once', (
    tester,
  ) async {
    final repository = _SmsRepository();
    await mount(tester, repository);
    repository.intent = {
      'compose': true,
      'recipients': ['12345', '+8613800138000'],
      'body': 'Warm launch',
    };
    repository.events.add('intent');
    await tester.pumpAndSettle();
    expect(find.byType(ComposeScreen), findsOneWidget);
    expect(find.text('12345'), findsOneWidget);
    expect(find.text('+8613800138000'), findsOneWidget);
    expect(find.text('Warm launch'), findsOneWidget);
    repository.events.add('intent');
    await tester.pumpAndSettle();
    expect(find.byType(ComposeScreen, skipOffstage: false), findsOneWidget);
    expect(repository.sent, isEmpty);
  });

  testWidgets('Empty external compose request still opens the editor', (
    tester,
  ) async {
    final repository = _SmsRepository()
      ..intent = {'compose': true, 'recipients': <String>[], 'body': ''};
    await mount(tester, repository);
    expect(find.byType(ComposeScreen), findsOneWidget);
    expect(
      tester.widget<TextField>(editor('Number')).controller!.text,
      isEmpty,
    );
  });

  testWidgets('A new external request opens above an existing composer', (
    tester,
  ) async {
    final repository = _SmsRepository();
    await mount(tester, repository);
    await tester.tap(find.byType(FloatingActionButton));
    await tester.pumpAndSettle();
    await tester.enterText(editor('Write a message…'), 'Original draft');
    repository.intent = {
      'compose': true,
      'recipients': ['12345'],
      'body': 'New external request',
    };
    repository.events.add('intent');
    await tester.pumpAndSettle();
    expect(find.text('New external request'), findsOneWidget);
    expect(find.byType(ComposeScreen, skipOffstage: false), findsNWidgets(2));
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(find.text('Original draft'), findsOneWidget);
  });

  testWidgets(
    'Conversation editor unlocks while post-send draft work is blocked',
    (tester) async {
      final repository = _SmsRepository();
      final address = (await repository.conversations()).first.address;
      repository.intent = {'address': address};
      await mount(tester, repository);
      expect(find.byType(ConversationScreen), findsOneWidget);
      repository.draftGate = Completer<void>();
      await tester.enterText(editor('Write a message…'), 'First message');
      await tester.pump();
      await tester.tap(find.byIcon(Icons.arrow_upward_rounded));
      await tester.pump();
      expect(repository.sent.length, 1);
      expect(
        tester.widget<TextField>(editor('Write a message…')).enabled,
        isTrue,
      );
      await tester.enterText(editor('Write a message…'), 'Second message');
      await tester.pump();
      await tester.tap(find.byIcon(Icons.arrow_upward_rounded));
      await tester.pump();
      expect(repository.sent.length, 2);
      repository.draftGate!.complete();
      await tester.pumpAndSettle();
    },
  );
}
