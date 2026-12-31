import 'dart:async';

import 'package:qingniao/l10n/app_strings.dart';
import 'package:flutter/material.dart';

import '../aurora/aurora_widgets.dart';
import '../aurora/aurora_tab_transition.dart';
import '../messaging/inbox_screen.dart';
import '../messaging/message_hub.dart';
import '../messaging/message_repository.dart';
import '../messaging/otp_screen.dart';
import '../settings/settings_screen.dart';
import '../sync/sync_engine.dart';
import 'compose_screen.dart';

class HomeShell extends StatefulWidget {
  const HomeShell({super.key, required this.repository, required this.hub});

  final MessageRepository repository;
  final MessageHub hub;

  @override
  State<HomeShell> createState() => _HomeShellState();
}

class _HomeShellState extends State<HomeShell> with WidgetsBindingObserver {
  int _index = 0;
  late final SyncEngine _sync = SyncEngine(widget.repository);
  Timer? _syncTimer;
  bool _syncing = false;
  int _syncTick = 0;
  int _intentTick = 0;
  int _syncGeneration = 0;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    widget.hub.addListener(_onHubChanged);
    widget.hub.setForeground(_foreground);
    widget.hub.start();
    _startForegroundSync();
  }

  bool get _foreground =>
      WidgetsBinding.instance.lifecycleState == null ||
      WidgetsBinding.instance.lifecycleState == AppLifecycleState.resumed;

  void _onHubChanged() {
    if (_intentTick != widget.hub.intentTick) {
      _intentTick = widget.hub.intentTick;
      if (mounted) _select(0);
    }
    if (_syncTick == widget.hub.syncTick) return;
    _syncTick = widget.hub.syncTick;
    _sync.invalidateState();
    _startForegroundSync();
  }

  Future<void> _startForegroundSync() async {
    final generation = ++_syncGeneration;
    _syncTimer?.cancel();
    _syncTimer = null;
    if (!_foreground) return;
    try {
      // Reading the switch does not require generating crypto keys or peers.
      final state = await _sync.state();
      if (!mounted || generation != _syncGeneration || !_foreground) return;
      if (!state.enabled) return;
      _syncTimer = Timer.periodic(
        const Duration(minutes: 2),
        (_) => _syncNow(),
      );
      await _syncNow();
    } catch (_) {}
  }

  Future<void> _syncNow() async {
    if (_syncing || !mounted || !_foreground) return;
    _syncing = true;
    try {
      await _sync.syncNow();
      await widget.hub.refresh(silent: true);
    } catch (_) {
    } finally {
      _syncing = false;
    }
  }

  @override
  void didHaveMemoryPressure() => widget.hub.releaseSearchIndex();

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    widget.hub.setForeground(state == AppLifecycleState.resumed);
    if (state == AppLifecycleState.paused) widget.hub.releaseSearchIndex();
    if (state == AppLifecycleState.resumed) {
      _sync.invalidateState();
      _startForegroundSync();
    } else {
      _syncGeneration++;
      _syncTimer?.cancel();
      _syncTimer = null;
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    widget.hub.removeListener(_onHubChanged);
    _syncTimer?.cancel();
    _sync.dispose();
    super.dispose();
  }

  void _select(int index) {
    if (_index == index) return;
    setState(() => _index = index);
  }

  Future<void> _markRead(bool verificationOnly) async {
    try {
      await widget.hub.markAllRead(verificationOnly: verificationOnly);
      if (!mounted) return;
      ScaffoldMessenger.of(context)
          .showSnackBar(SnackBar(content: Text(tr('Mark all as read'))));
    } catch (error) {
      if (!mounted) return;
      ScaffoldMessenger.of(context)
          .showSnackBar(SnackBar(content: Text(messageError(error))));
    }
  }

  Future<void> _compose() async {
    await Navigator.of(context).push(
      MaterialPageRoute<void>(
        builder: (_) =>
            ComposeScreen(repository: widget.repository, hub: widget.hub),
      ),
    );
    widget.hub.refresh(silent: true);
  }

  @override
  Widget build(BuildContext context) {
    return AnimatedBuilder(
      animation: widget.hub,
      builder: (context, _) {
        final hub = widget.hub;
        final wide = MediaQuery.sizeOf(context).width >= 840;
        final destinations = [
          AuroraNavDestination(
            icon: Icons.forum_outlined,
            selectedIcon: Icons.forum_rounded,
            label: tr('Messages'),
            badge: hub.unread,
            onLongPress: () => _markRead(false),
          ),
          AuroraNavDestination(
            icon: Icons.shield_outlined,
            selectedIcon: Icons.shield_rounded,
            label: tr('Verification codes'),
            badge: hub.otpUnread,
            onLongPress: () => _markRead(true),
          ),
          AuroraNavDestination(
            icon: Icons.tune_rounded,
            selectedIcon: Icons.tune_rounded,
            label: tr('Settings'),
          ),
        ];
        return AuroraScaffold(
          extendBody: !wide,
          resizeToAvoidBottomInset: false,
          floatingActionButton: _index == 0 && hub.access.ready
              ? Padding(
                  padding: const EdgeInsetsDirectional.only(bottom: 4),
                  child: AuroraFab(
                    icon: Icons.edit_rounded,
                    label: tr("Compose"),
                    tooltip: tr("Compose"),
                    onTap: _compose,
                  ),
                )
              : null,
          floatingActionButtonLocation: FloatingActionButtonLocation.endFloat,
          bottomNavigationBar: wide
              ? null
              : SafeArea(
                  top: false,
                  minimum: const EdgeInsets.only(bottom: 2),
                  child: AuroraNavBar(
                    index: _index,
                    onSelected: _select,
                    destinations: destinations,
                  ),
                ),
          body: Row(
            children: [
              if (wide)
                SafeArea(
                  right: false,
                  child: NavigationRail(
                    selectedIndex: _index,
                    onDestinationSelected: _select,
                    extended: true,
                    scrollable: true,
                    minExtendedWidth: 224,
                    destinations: [
                      for (final destination in destinations)
                        NavigationRailDestination(
                          icon: destination.railIcon(false),
                          selectedIcon: destination.railIcon(true),
                          label: ConstrainedBox(
                            constraints: const BoxConstraints(maxWidth: 162),
                            child: GestureDetector(
                              onLongPress: destination.onLongPress,
                              child: Text(destination.label),
                            ),
                          ),
                        ),
                    ],
                  ),
                ),
              Expanded(
                child: Align(
                  alignment: Alignment.topCenter,
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(maxWidth: 820),
                    child: AuroraTabTransition(
                      index: _index,
                      children: [
                        InboxScreen(repository: widget.repository, hub: hub),
                        OtpScreen(repository: widget.repository, hub: hub),
                        SettingsScreen(repository: widget.repository, hub: hub),
                      ],
                    ),
                  ),
                ),
              ),
            ],
          ),
        );
      },
    );
  }
}
