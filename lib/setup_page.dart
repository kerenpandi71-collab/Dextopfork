import 'dart:async';

import 'package:flutter/services.dart';
import 'package:free_dextop/expressive/dextop_expressive.dart';
import 'package:free_dextop/l10n/app_localizations.dart';
import 'package:material_3_expressive/material_3_expressive.dart';
import 'package:material_ui/material_ui.dart';

class GestureDemoFlow extends StatefulWidget {
  const GestureDemoFlow({
    required this.title,
    required this.done,
    required this.back,
    super.key,
  });
  final String title;
  final String done;
  final String back;

  @override
  State<GestureDemoFlow> createState() => _GestureDemoFlowState();
}

class _GestureDemoFlowState extends State<GestureDemoFlow>
    with SingleTickerProviderStateMixin {
  static const channel = MethodChannel('app.freedextop/display');
  var step = 0;
  final pointers = <int, Offset>{};
  var triggered = false;
  late final controller = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 1500),
  )..repeat();

  Future<void> orient() => SystemChrome.setPreferredOrientations(
    step == 0
        ? const [
            DeviceOrientation.landscapeLeft,
            DeviceOrientation.landscapeRight,
          ]
        : const [DeviceOrientation.portraitUp],
  );

  @override
  void initState() {
    super.initState();
    SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
    orient();
  }

  void down(PointerDownEvent event) {
    pointers[event.pointer] = event.position;
    if (pointers.length >= 3) triggered = false;
  }

  void move(PointerMoveEvent event) {
    if (triggered || pointers.length < 3) return;
    final start = pointers[event.pointer];
    if (start == null) return;
    final delta = event.position - start;
    final valid = step == 0
        ? start.dx <= 140 && delta.dx >= 90 && delta.dx.abs() > delta.dy.abs()
        : start.dy <= 140 && delta.dy >= 90 && delta.dy.abs() > delta.dx.abs();
    if (valid) {
      triggered = true;
      unawaited(channel.invokeMethod<void>('showOverlayDemo'));
    }
  }

  void end(PointerEvent event) => pointers.remove(event.pointer);

  Future<void> change(int value) async {
    await channel.invokeMethod<void>('hideOverlayDemo');
    pointers.clear();
    triggered = false;
    setState(() => step = value);
    await orient();
  }

  Future<void> finish() async {
    await channel.invokeMethod<void>('hideOverlayDemo');
    await SystemChrome.setPreferredOrientations(DeviceOrientation.values);
    await SystemChrome.setEnabledSystemUIMode(SystemUiMode.edgeToEdge);
    if (mounted) Navigator.pop(context);
  }

  @override
  void dispose() {
    controller.dispose();
    channel.invokeMethod<void>('hideOverlayDemo');
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => EnsureDextopExpressive(
    child: PopScope(
      canPop: false,
      child: Builder(
        builder: (context) => Scaffold(
          backgroundColor: Theme.of(context).colorScheme.surface,
          body: Listener(
            behavior: HitTestBehavior.opaque,
            onPointerDown: down,
            onPointerMove: move,
            onPointerUp: end,
            onPointerCancel: end,
            child: SafeArea(
              child: Padding(
                padding: const EdgeInsets.all(28),
                child: Column(
                  children: [
                    Text(
                      widget.title,
                      textAlign: TextAlign.center,
                      style: Theme.of(context).textTheme.titleLarge,
                    ),
                    const SizedBox(height: 12),
                    Text(
                      step == 0
                          ? AppLocalizations.of(context).setupGestureLandscape
                          : AppLocalizations.of(context).setupGesturePortrait,
                      textAlign: TextAlign.center,
                      style: Theme.of(context).textTheme.titleLarge,
                    ),
                    Expanded(
                      child: AnimatedBuilder(
                        animation: controller,
                        builder: (context, _) => LayoutBuilder(
                          builder: (context, box) {
                            final moveProgress = Curves.easeInOutCubic
                                .transform(
                                  ((controller.value - .08) / .60).clamp(
                                    0.0,
                                    1.0,
                                  ),
                                );
                            final alpha = controller.value < .08
                                ? controller.value / .08 * .72
                                : controller.value < .70
                                ? .72
                                : controller.value < .92
                                ? (1 - (controller.value - .70) / .22) * .72
                                : 0.0;
                            const size = 64.0, gap = 18.0, inset = 20.0;
                            final travel = step == 0
                                ? box.maxWidth - size - inset * 2
                                : box.maxHeight - size - inset * 2;
                            return Stack(
                              children: List.generate(
                                3,
                                (i) => Positioned(
                                  left: step == 0
                                      ? inset + travel * moveProgress
                                      : box.maxWidth / 2 -
                                            114 +
                                            i * (size + gap),
                                  top: step == 1
                                      ? inset + travel * moveProgress
                                      : box.maxHeight / 2 -
                                            114 +
                                            i * (size + gap),
                                  child: Opacity(
                                    opacity: alpha.clamp(0.0, 1.0),
                                    child: Container(
                                      width: size,
                                      height: size,
                                      decoration: BoxDecoration(
                                        shape: BoxShape.circle,
                                        border: Border.all(
                                          color: Theme.of(context)
                                              .colorScheme
                                              .primary,
                                          width: 3,
                                        ),
                                        color: Theme.of(context)
                                            .colorScheme
                                            .primaryContainer
                                            .withValues(alpha: .5),
                                      ),
                                    ),
                                  ),
                                ),
                              ),
                            );
                          },
                        ),
                      ),
                    ),
                    Row(
                      mainAxisAlignment: MainAxisAlignment.center,
                      children: [
                        if (step == 1) ...[
                          M3EButton.outlined(
                            onPressed: () => change(0),
                            icon: const Icon(M3EIcons.arrow_back_rounded),
                            label: Text(widget.back),
                          ),
                          const SizedBox(width: 16),
                        ],
                        Text('${step + 1} / 2'),
                        const SizedBox(width: 20),
                        M3EButton.filled(
                          onPressed: () => step == 0 ? change(1) : finish(),
                          icon: Icon(
                            step == 0
                                ? M3EIcons.arrow_forward_rounded
                                : M3EIcons.check_rounded,
                          ),
                          label: Text(
                            step == 0
                                ? AppLocalizations.of(context).setupGestureNext
                                : widget.done,
                          ),
                        ),
                      ],
                    ),
                  ],
                ),
              ),
            ),
          ),
        ),
      ),
    ),
  );
}
