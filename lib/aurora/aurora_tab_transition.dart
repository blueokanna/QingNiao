import 'package:flutter/material.dart';

import 'aurora_engine.dart';
import 'aurora_motion.dart';

class AuroraTabTransition extends StatefulWidget {
  const AuroraTabTransition({
    super.key,
    required this.index,
    required this.children,
  });

  final int index;
  final List<Widget> children;

  @override
  State<AuroraTabTransition> createState() => _AuroraTabTransitionState();
}

class _AuroraTabTransitionState extends State<AuroraTabTransition> {
  late final _springs = List.generate(
    widget.children.length,
    (index) => AuroraEngine.instance.spring(
      value: index == widget.index ? 1 : 0,
      stiffness: 380,
      dampingRatio: .86,
    ),
  );
  late final Set<int> _visited = {widget.index};

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (AuroraMotion.isReduced(context) ||
        !TickerMode.valuesOf(context).enabled) {
      for (var i = 0; i < _springs.length; i++) {
        _springs[i].jumpTo(i == widget.index ? 1 : 0);
      }
    }
  }

  @override
  void didUpdateWidget(AuroraTabTransition oldWidget) {
    super.didUpdateWidget(oldWidget);
    assert(widget.children.length == _springs.length);
    if (oldWidget.index == widget.index) return;
    _visited.add(widget.index);
    final reduce =
        AuroraMotion.isReduced(context) ||
        !TickerMode.valuesOf(context).enabled;
    for (var i = 0; i < _springs.length; i++) {
      final target = i == widget.index ? 1.0 : 0.0;
      if (reduce) {
        _springs[i].jumpTo(target);
      } else {
        _springs[i].animateTo(target);
      }
    }
  }

  @override
  void dispose() {
    for (final spring in _springs) {
      AuroraEngine.instance.releaseSpring(spring);
    }
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => ClipRect(
    child: Stack(
      fit: StackFit.expand,
      children: [
        for (final i in [
          ..._visited.where((index) => index != widget.index),
          widget.index,
        ])
          AnimatedBuilder(
            key: ValueKey(i),
            animation: _springs[i],
            child: RepaintBoundary(
              child: ExcludeFocus(
                excluding: i != widget.index,
                child: TickerMode(
                  enabled: i == widget.index,
                  child: widget.children[i],
                ),
              ),
            ),
            builder: (context, child) {
              final spring = _springs[i];
              final selected = i == widget.index;
              // Release inactive page elements and their listeners after exit.
              if (!selected && spring.settled) return const SizedBox.shrink();
              final opacity = Curves.easeOut.transform(
                spring.value.clamp(0.0, 1.0),
              );
              return IgnorePointer(
                ignoring: !selected,
                child: ExcludeSemantics(
                  excluding: !selected,
                  child: Opacity(
                    opacity: opacity,
                    child: Transform.translate(
                      offset: Offset(0, 16 * (1 - spring.value)),
                      child: child,
                    ),
                  ),
                ),
              );
            },
          ),
      ],
    ),
  );
}
