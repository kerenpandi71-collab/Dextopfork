import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'package:free_dextop/l10n/current_localizations.dart';
import 'package:free_dextop/main.dart';
import 'package:material_3_expressive/material_3_expressive.dart';

/// Simple tab that lists every setting Dextop needs and lets the user grant
/// it in one tap. Statuses come from the native `status()` payload.
class PermissionsTab extends StatefulWidget {
  const PermissionsTab({this.onRefresh, super.key});

  /// Called after a grant flow finishes so the home screen reloads too.
  final Future<void> Function()? onRefresh;

  @override
  State<PermissionsTab> createState() => _PermissionsTabState();
}

class _PermissionsTabState extends State<PermissionsTab> {
  final bridge = NativeBridge();
  var status = <String, dynamic>{};
  var busy = false;

  @override
  void initState() {
    super.initState();
    refresh();
  }

  Future<void> refresh() async {
    try {
      final value = await bridge.status();
      if (!mounted) return;
      setState(() => status = value);
    } on Exception {
      // Keep the previous status when the engine is busy.
    }
    await widget.onRefresh?.call();
  }

  Future<void> run(Future<Object?>? Function() action) async {
    if (busy) return;
    setState(() => busy = true);
    try {
      await action();
      await refresh();
    } on Exception catch (error) {
      if (mounted) {
        final message = error is PlatformException
            ? error.message ?? error.code
            : error.toString();
        ScaffoldMessenger.of(
          context,
        ).showSnackBar(SnackBar(content: Text(message)));
      }
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    return Scaffold(
      backgroundColor: colors.surface,
      body: CustomScrollView(
        key: const ValueKey('permissions'),
        slivers: [
          M3EAppBar.sliver(
            pinned: true,
            variant: M3EAppBarVariant.largeFlexible,
            titleText: currentLocalizations().permissionsTabTitle,
          ),
          SliverPadding(
            padding: const EdgeInsets.fromLTRB(16, 4, 16, 32),
            sliver: SliverList.list(
              children: [
                Text(
                  currentLocalizations().permissionsTabIntro,
                  style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                    color: colors.onSurfaceVariant,
                  ),
                ),
                const SizedBox(height: 16),
                _PermissionCard(
                  icon: Icons.admin_panel_settings_outlined,
                  title: currentLocalizations().permissionsSecureSettingsTitle,
                  description: currentLocalizations()
                      .permissionsSecureSettingsDescription,
                  granted: status['privileged'] == true,
                  busy: busy,
                  actions: [
                    (
                      currentLocalizations().permissionsActionGrant,
                      () => run(bridge.requestShizuku),
                    ),
                    (
                      currentLocalizations().permissionsOpenSettings,
                      () => run(bridge.openShizuku),
                    ),
                  ],
                ),
                _PermissionCard(
                  icon: Icons.settings_input_antenna_outlined,
                  title: currentLocalizations()
                      .permissionsWirelessDebuggingTitle,
                  description: currentLocalizations()
                      .permissionsWirelessDebuggingDescription,
                  granted: status['wirelessDebuggingEnabled'] == true,
                  busy: busy,
                  actions: [
                    (
                      currentLocalizations().permissionsOpenSettings,
                      () => run(bridge.openWirelessDebugging),
                    ),
                  ],
                ),
                _PermissionCard(
                  icon: Icons.layers_outlined,
                  title: currentLocalizations().permissionsOverlayTitle,
                  description: currentLocalizations()
                      .permissionsOverlayDescription,
                  granted: status['canDrawOverlays'] == true,
                  busy: busy,
                  actions: [
                    (
                      currentLocalizations().permissionsOpenSettings,
                      () => run(bridge.openOverlaySettings),
                    ),
                  ],
                ),
                _PermissionCard(
                  icon: Icons.notifications_outlined,
                  title: currentLocalizations().permissionsNotificationsTitle,
                  description: currentLocalizations()
                      .permissionsNotificationsDescription,
                  granted: status['embeddedNotificationGranted'] == true,
                  busy: busy,
                  actions: [
                    (
                      currentLocalizations().permissionsActionGrant,
                      () => run(bridge.requestEmbeddedNotificationPermission),
                    ),
                  ],
                ),
                _PermissionCard(
                  icon: Icons.battery_saver_outlined,
                  title: currentLocalizations().permissionsBatteryTitle,
                  description: currentLocalizations()
                      .permissionsBatteryDescription,
                  granted: status['ignoringBatteryOptimizations'] == true,
                  busy: busy,
                  actions: [
                    (
                      currentLocalizations().permissionsOpenSettings,
                      () => run(bridge.openBatteryOptimizationSettings),
                    ),
                  ],
                ),
                _PermissionCard(
                  icon: Icons.accessibility_new_outlined,
                  title: currentLocalizations().permissionsAccessibilityTitle,
                  description: currentLocalizations()
                      .permissionsAccessibilityDescription,
                  granted: status['accessibilityEnabled'] == true,
                  busy: busy,
                  actions: [
                    (
                      currentLocalizations().permissionsOpenSettings,
                      () => run(bridge.openAccessibility),
                    ),
                  ],
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

class _PermissionCard extends StatelessWidget {
  const _PermissionCard({
    required this.icon,
    required this.title,
    required this.description,
    required this.granted,
    required this.busy,
    required this.actions,
  });

  final IconData icon;
  final String title;
  final String description;
  final bool granted;
  final bool busy;
  final List<(String, VoidCallback)> actions;

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    return Card(
      margin: const EdgeInsets.only(bottom: 12),
      elevation: 0,
      color: colors.surfaceContainerLow,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(icon, size: 22, color: colors.primary),
                const SizedBox(width: 12),
                Expanded(
                  child: Text(
                    title,
                    style: Theme.of(context).textTheme.titleMedium?.copyWith(
                      fontWeight: FontWeight.w700,
                    ),
                  ),
                ),
                Container(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 10,
                    vertical: 4,
                  ),
                  decoration: ShapeDecoration(
                    color: granted
                        ? colors.secondaryContainer
                        : colors.errorContainer,
                    shape: const StadiumBorder(),
                  ),
                  child: Text(
                    granted
                        ? currentLocalizations().permissionsGranted
                        : currentLocalizations().permissionsNotGranted,
                    style: Theme.of(context).textTheme.labelSmall?.copyWith(
                      color: granted
                          ? colors.onSecondaryContainer
                          : colors.onErrorContainer,
                      fontWeight: FontWeight.w700,
                    ),
                  ),
                ),
              ],
            ),
            const SizedBox(height: 8),
            Text(
              description,
              style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                color: colors.onSurfaceVariant,
              ),
            ),
            const SizedBox(height: 12),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                for (final (label, action) in actions)
                  FilledButton.tonal(
                    onPressed: busy ? null : action,
                    style: FilledButton.styleFrom(
                      visualDensity: VisualDensity.compact,
                    ),
                    child: Text(label),
                  ),
              ],
            ),
          ],
        ),
      ),
    );
  }
}
