import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

import 'url_opening_strategy.dart';

// Internal identity handoff; this file is not exported by the public barrel.
class OctopusViewEventScope extends InheritedWidget {
  const OctopusViewEventScope({
    super.key,
    required this.onViewChanged,
    required super.child,
  });

  final ValueChanged<int?> onViewChanged;

  static Future<void> handleUrl(
    String url,
    int? viewId,
    UrlOpeningStrategy Function(String)? decide,
  ) async {
    final strategy = decide?.call(url) ?? UrlOpeningStrategy.handledByOctopus;
    if (strategy == UrlOpeningStrategy.handledByOctopus && viewId != null) {
      await OptionalMethodChannel(
        'octopus_sdk_flutter/native_view/$viewId',
      ).invokeMethod<void>('openUrl', url);
    }
  }

  @override
  bool updateShouldNotify(OctopusViewEventScope oldWidget) => false;
}

/// Reports the native view ID until disposal. On Android it also disables
/// system Back when the host route or tab is hidden.
class OctopusViewVisibility extends StatefulWidget {
  const OctopusViewVisibility({
    super.key,
    required this.builder,
    this.isVisible = true,
  });

  final Widget Function(ValueChanged<int> onCreated) builder;
  final bool isVisible;

  @override
  State<OctopusViewVisibility> createState() => _OctopusViewVisibilityState();
}

class _OctopusViewVisibilityState extends State<OctopusViewVisibility> {
  MethodChannel? _channel;
  bool _visible = false;
  ValueChanged<int?>? _onViewChanged;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _updateVisibility();
  }

  @override
  void didUpdateWidget(OctopusViewVisibility oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.isVisible != widget.isVisible) _updateVisibility();
  }

  void _updateVisibility() {
    if (defaultTargetPlatform != TargetPlatform.android) return;
    final visible =
        widget.isVisible &&
        // TickerMode.valuesOf needs Flutter 3.35; the package floor is 3.10.
        // ignore: deprecated_member_use
        TickerMode.of(context) &&
        Visibility.of(context) &&
        (ModalRoute.of(context)?.isCurrent ?? true);
    if (_visible != visible) {
      _visible = visible;
      _sendVisibility();
    }
  }

  void _onCreated(int id) {
    if (!mounted) return;
    _onViewChanged = context
        .getInheritedWidgetOfExactType<OctopusViewEventScope>()
        ?.onViewChanged;
    _onViewChanged?.call(id);
    if (defaultTargetPlatform == TargetPlatform.android) {
      _channel = MethodChannel('octopus_sdk_flutter/native_view/$id');
      _sendVisibility();
    }
  }

  void _sendVisibility() {
    _channel?.invokeMethod<void>('setVisible', _visible).catchError((
      Object error,
      StackTrace stack,
    ) {
      if (!mounted) return;
      FlutterError.reportError(
        FlutterErrorDetails(
          exception: error,
          stack: stack,
          library: 'octopus_sdk_flutter',
          context: ErrorDescription(
            'updating embedded Android view visibility',
          ),
        ),
      );
    });
  }

  @override
  void dispose() {
    _onViewChanged?.call(null);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => widget.builder(_onCreated);
}
