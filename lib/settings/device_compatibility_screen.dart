import 'package:qingniao/l10n/app_strings.dart';
import 'package:flutter/material.dart';

import '../aurora/aurora_theme.dart';
import '../aurora/aurora_widgets.dart';
import '../messaging/format.dart';
import '../messaging/message_repository.dart';
import '../messaging/models.dart';

class DeviceCompatibilityScreen extends StatefulWidget {
  const DeviceCompatibilityScreen({super.key, required this.repository});
  final MessageRepository repository;

  @override
  State<DeviceCompatibilityScreen> createState() =>
      _DeviceCompatibilityScreenState();
}

class _DeviceCompatibilityScreenState extends State<DeviceCompatibilityScreen>
    with WidgetsBindingObserver {
  Map<dynamic, dynamic>? _device;
  Map<dynamic, dynamic>? _access;
  Map<dynamic, dynamic>? _capabilities;
  Map<dynamic, dynamic>? _delivery;
  bool _testing = false;
  bool _requestingAccess = false;
  bool _loading = true;
  String? _error;
  int _request = 0;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _refresh();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) _refresh();
  }

  Future<void> _refresh() async {
    final request = ++_request;
    if (mounted) {
      setState(() {
        _loading = true;
        _error = null;
      });
    }
    try {
      final data = await Future.wait([
        widget.repository.invoke<Map>('deviceDiagnostics'),
        widget.repository.invoke<Map>('access'),
        widget.repository.invoke<Map>('notificationCapabilities'),
        // A damaged or busy journal must not hide the role and permission controls.
        widget.repository
            .invoke<Map>('incomingSmsStatus')
            .catchError((_) => null),
      ]);
      if (!mounted || request != _request) return;
      setState(() {
        _device = data[0];
        _access = data[1];
        _capabilities = data[2];
        _delivery = data[3];
      });
    } catch (_) {
      if (mounted && request == _request) {
        setState(() => _error = tr("Unable to read device status. Try again."));
      }
    } finally {
      if (mounted && request == _request) setState(() => _loading = false);
    }
  }

  Future<void> _retryIncoming() async {
    final request = ++_request;
    setState(() {
      _loading = true;
      _error = null;
    });
    try {
      final status = await widget.repository.invoke<Map>('retryIncomingSms');
      if (!mounted || request != _request) return;
      setState(() => _delivery = status);
    } catch (_) {
      if (!mounted || request != _request) return;
      setState(() => _error = tr('Unable to read device status. Try again.'));
    } finally {
      if (mounted && request == _request) setState(() => _loading = false);
    }
  }

  Future<void> _openStartup() async {
    try {
      if (await widget.repository.openAutoStartSettings()) return;
    } catch (_) {
      if (mounted) await _open('appSettings');
    }
    if (mounted) {
      showAuroraSnack(
        context,
        tr('Startup settings are unavailable. Use App info instead.'),
      );
    }
  }

  Future<void> _openBatterySettings() async {
    try {
      if (await widget.repository.requestBatteryUnrestricted()) return;
    } catch (_) {
      // Android may restrict both the request dialog and the optimization list.
    }
    if (mounted) await _open('appSettings');
  }

  Future<void> _open(String method, [MessageRecord? arguments]) async {
    try {
      await widget.repository.invoke<void>(method, arguments);
    } catch (_) {
      if (mounted) {
        showAuroraSnack(
          context,
          tr(
            "This settings page is unavailable. Open App info in system settings.",
          ),
        );
      }
    }
  }

  Future<void> _requestAccess() async {
    setState(() => _requestingAccess = true);
    try {
      await widget.repository.requestAccess();
      if (mounted) await _refresh();
    } catch (error) {
      if (mounted) showAuroraSnack(context, messageError(error));
    } finally {
      if (mounted) setState(() => _requestingAccess = false);
    }
  }

  Future<void> _testNotification(List<Map> channels) async {
    setState(() => _testing = true);
    try {
      String? channelId;
      if (channels.length == 1) {
        channelId = channels.first['id'] as String;
      } else if (channels.length > 1) {
        channelId = await showAuroraSheet<String>(
          context: context,
          builder: (context) => ListView(
            shrinkWrap: true,
            children: [
              for (final channel in channels)
                AuroraSettingTile(
                  title: channel['label'] as String,
                  subtitle: tr(
                    channel['enabled'] == true ? 'Enabled' : 'Disabled',
                  ),
                  icon: Icons.sim_card_outlined,
                  onTap: () => Navigator.pop(context, channel['id'] as String),
                ),
            ],
          ),
        );
        if (channelId == null || !mounted) return;
      }
      final posted = await widget.repository.invoke<bool>('testNotification', {
        if (channelId != null) 'channelId': channelId,
      });
      if (!mounted) return;
      showAuroraSnack(
        context,
        posted == true
            ? tr(
                'Test notification requested. The system decides how to display it.',
              )
            : tr('Notifications are not allowed'),
        icon: posted == true
            ? Icons.notifications_active_outlined
            : Icons.notifications_off_outlined,
      );
      await _refresh();
    } catch (error) {
      if (mounted) {
        showAuroraSnack(
          context,
          messageError(error),
          icon: Icons.error_outline_rounded,
        );
      }
    } finally {
      if (mounted) setState(() => _testing = false);
    }
  }

  Widget _deliveryStatus(AccessState access) {
    final stop = _delivery?['lastStopAt'] as int?;
    final received = _delivery?['receivedAt'] as int?;
    final completed = _delivery?['completedAt'] as int?;
    final pending = _delivery?['pending'] as int?;
    final alert = switch (_delivery?['alert']) {
      'POSTED' => tr('Notification submitted to Android'),
      'DISABLED' => tr('Notifications are not allowed'),
      'FILTERED' => tr('Blocked sender or muted conversation'),
      'READ' => tr('Already read'),
      'FAILED' => tr('Notification failed'),
      _ => null,
    };
    return AuroraSection(
      title: tr('Receiving messages in the background'),
      children: [
        if (stop != null)
          AuroraSettingTile(
            icon: Icons.power_settings_new_rounded,
            title: tr('Last recorded app stop'),
            subtitle:
                '${MessageFormat.fullDate(stop)} · ${tr('Allow background activity in system settings')}',
            onTap: () => _open('appSettings'),
          ),
        AuroraSettingTile(
          icon: Icons.move_to_inbox_outlined,
          title: tr('Last SMS received by Qingniao'),
          subtitle: received != null
              ? MessageFormat.fullDate(received)
              : _delivery == null
              ? tr('Unavailable')
              : tr('No recent record'),
        ),
        if (completed != null)
          AuroraSettingTile(
            icon: Icons.done_all_rounded,
            title: tr('Last SMS saved to the system inbox'),
            subtitle: [MessageFormat.fullDate(completed), ?alert].join(' · '),
          ),
        if (pending != null && pending > 0) ...[
          AuroraSettingTile(
            icon: Icons.schedule_rounded,
            title: tr('SMS waiting to be saved: {p0}', [pending]),
          ),
          if (access.defaultApp && access.readSms && access.receiveSms)
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
              child: FilledButton.tonalIcon(
                onPressed: _loading ? null : _retryIncoming,
                icon: const Icon(Icons.replay_rounded),
                label: Text(tr('Retry')),
              ),
            ),
        ],
        Padding(
          padding: const EdgeInsets.fromLTRB(16, 4, 16, 12),
          child: Text(
            tr(
              'Android can wake the default SMS app when it is closed. After a force stop, open Qingniao once to resume delivery.',
            ),
            style: context.texts.bodySmall?.copyWith(
              color: context.colors.onSurfaceVariant,
            ),
          ),
        ),
      ],
    );
  }

  Widget _status(
    String label,
    bool? enabled, {
    String yes = "Enabled",
    String no = "Disabled",
  }) {
    return AuroraSettingTile(
      title: label,
      subtitle: enabled == null ? tr('Unavailable') : tr(enabled ? yes : no),
      icon: enabled == true ? Icons.check_circle_outline : Icons.info_outline,
    );
  }

  @override
  Widget build(BuildContext context) {
    final device = _device ?? const {};
    final access = _access ?? const {};
    final smsAccess = AccessState.fromMap(access);
    final systemSmsPackage = access['systemSmsPackage'] as String?;
    final manufacturer = (device['manufacturer'] as String? ?? '')
        .toLowerCase();
    final oplus = ['oneplus', 'oppo', 'realme', 'oplus'].contains(manufacturer);
    final channels =
        (device['messageChannels'] as List?)?.whereType<Map>().toList(
          growable: false,
        ) ??
        const <Map>[];
    final guidance = switch (manufacturer) {
      'oneplus' || 'oppo' || 'realme' || 'oplus' => tr(
        "ColorOS and OxygenOS may restrict background tasks. If tasks are delayed, check background activity, startup and notification settings. Menu names vary by system version.",
      ),
      'xiaomi' || 'redmi' || 'poco' => tr(
        "HyperOS and MIUI may restrict background tasks. If tasks are delayed, check battery, startup and notification settings. Menu names vary by system version.",
      ),
      _ => tr(
        "Battery and background restrictions may delay tasks. SMS and MMS also depend on permissions, SIM status and carrier configuration.",
      ),
    };
    return AuroraScaffold(
      appBar: AppBar(
        title: Text(tr('Device diagnostics')),
        actions: [
          IconButton(
            onPressed: _loading ? null : _refresh,
            tooltip: tr('Refresh'),
            icon: const Icon(Icons.refresh_rounded),
          ),
        ],
      ),
      body: SafeArea(
        top: false,
        child: ListView(
          padding: const EdgeInsets.only(bottom: 20),
          children: [
            if (_loading) const LinearProgressIndicator(),
            if (_error case final error?)
              Padding(
                padding: const EdgeInsets.all(20),
                child: Text(
                  error,
                  style: TextStyle(color: context.colors.error),
                ),
              ),
            if (_device != null) ...[
              AuroraLargeHeader(
                title: '${device['manufacturer']} ${device['model']}',
                description:
                    'Android API ${device['sdk']} · ${device['packageName']}',
              ),
              AuroraSection(
                title: tr('SMS permissions'),
                children: [
                  _status(
                    tr("Default SMS role"),
                    smsAccess.roleAvailable ? smsAccess.defaultApp : null,
                  ),
                  AuroraSettingTile(
                    icon: Icons.sms_outlined,
                    title: tr('Default messaging app in Android'),
                    subtitle: systemSmsPackage == null
                        ? tr('Unavailable')
                        : systemSmsPackage == device['packageName']
                        ? tr('Qingniao')
                        : systemSmsPackage,
                    onTap: _requestingAccess
                        ? null
                        : () => _open('defaultAppsSettings'),
                  ),
                  _status(
                    tr('SMS components registered with Android'),
                    device['smsComponentsReady'] as bool?,
                  ),
                  _status(tr("Read SMS"), access['readSms'] as bool?),
                  _status(tr("Receive SMS"), access['receiveSms'] as bool?),
                  _status(tr("Send SMS"), access['sendSms'] as bool?),
                  if (!smsAccess.ready)
                    Padding(
                      padding: const EdgeInsets.fromLTRB(16, 4, 16, 12),
                      child: FilledButton.tonalIcon(
                        onPressed: _loading || _requestingAccess
                            ? null
                            : _requestAccess,
                        icon: const Icon(Icons.sms_outlined),
                        label: Text(
                          smsAccess.defaultApp
                              ? tr('SMS access needs attention')
                              : tr('Set as default SMS app'),
                        ),
                      ),
                    ),
                ],
              ),
              _deliveryStatus(smsAccess),
              AuroraSection(
                title: tr('Notification settings'),
                children: [
                  _status(
                    tr('New message notifications'),
                    device['messageAlertsEnabled'] as bool?,
                  ),
                  AuroraSettingTile(
                    title: tr('Notification permission'),
                    subtitle: device['notificationsEnabled'] == true
                        ? tr('New message notifications are allowed')
                        : tr('Notifications are not allowed'),
                    icon: Icons.notifications_outlined,
                    onTap: () => _open('notificationSettings'),
                  ),
                  for (final channel in channels)
                    AuroraSettingTile(
                      title: channel['label'] as String,
                      subtitle: tr(
                        channel['enabled'] == true ? 'Enabled' : 'Disabled',
                      ),
                      icon: Icons.sim_card_outlined,
                      onTap: () => _open('messageChannelSettings', {
                        'id': channel['id'],
                      }),
                    ),
                  _status(
                    tr('Live update indicator'),
                    _capabilities?['fluidCloudEnabled'] == true &&
                        _capabilities?['fluidCloudActive'] == true,
                    yes: tr(
                      'Enabled · Supported systems may show unread message live updates',
                    ),
                    no: tr('Disabled · Use standard notifications'),
                  ),
                  Padding(
                    padding: const EdgeInsets.fromLTRB(16, 4, 16, 12),
                    child: FilledButton.icon(
                      onPressed: _testing
                          ? null
                          : () => _testNotification(channels),
                      icon: const Icon(Icons.notifications_active_outlined),
                      label: Text(
                        _testing ? tr('Sending') : tr('Send test notification'),
                      ),
                    ),
                  ),
                ],
              ),
              AuroraSection(
                title: tr('App permissions and background settings'),
                children: [
                  if (device['hardwareAccelerated'] case final bool accelerated)
                    _status(tr('Window hardware acceleration'), accelerated),
                  _status(
                    tr('Background restriction'),
                    device['batteryRestricted'] == null
                        ? null
                        : device['batteryRestricted'] == false,
                    yes: tr("No background restriction reported"),
                    no: tr("Background activity is restricted"),
                  ),
                  AuroraSettingTile(
                    title: tr('Battery optimization exemption'),
                    subtitle: device['batteryOptimizationExcluded'] == true
                        ? tr('Allowed')
                        : tr('Reduce restrictions while the screen is off'),
                    icon: Icons.battery_saver_outlined,
                    onTap: _openBatterySettings,
                  ),
                  _status(
                    tr("Battery saver"),
                    device['powerSaveMode'] as bool?,
                  ),
                  AuroraSettingTile(
                    title: tr('App settings'),
                    icon: Icons.settings_outlined,
                    onTap: () => _open('appSettings'),
                  ),
                  if (oplus)
                    AuroraSettingTile(
                      title: tr('OPPO / OnePlus startup settings'),
                      icon: Icons.power_settings_new_rounded,
                      subtitle: tr(
                        'Open device startup or background settings',
                      ),
                      onTap: _openStartup,
                    ),
                  AuroraSettingTile(
                    title: tr('Battery optimization'),
                    subtitle: guidance,
                    icon: Icons.battery_saver_outlined,
                    onTap: () => _open('batterySettings'),
                  ),
                ],
              ),
            ],
          ],
        ),
      ),
    );
  }
}
