import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:octopus_sdk_flutter/octopus_sdk_flutter.dart';

import '../app_state.dart';
import '../auth/connect_user_result.dart';
import '../octopus_demo_config.dart';
import '../widgets/key_value_card.dart';
import '../widgets/scenario_scaffold.dart';

/// Connection scenario — `connectUser` / `disconnectUser`.
class ConnectionScenario extends StatelessWidget {
  const ConnectionScenario({super.key});

  /// Granular label for the current connection state.
  ///
  /// Distinguishes a real connected user from an anonymous **guest** session
  /// (the SDK auto-establishes a guest after `disconnectUser` on a
  /// forced-login community). **Platform note:** `OctopusConnected.isGuest` is
  /// reported on both platforms — Android natively, iOS via
  /// `OctopusProfile.isGuest` (native iOS SDK `1.12.6+`).
  static String _connectionLabel(OctopusConnectionState? state) =>
      switch (state) {
        OctopusConnected(isGuest: true) => 'Connected (guest)',
        OctopusConnected() => 'Connected',
        _ => 'Not connected',
      };

  @override
  Widget build(BuildContext context) {
    final app = AppScope.of(context);
    return ScenarioScaffold(
      title: 'Connection',
      api: 'connectUser / disconnectUser',
      verifyInCommunity: true,
      description:
          'Connect the demo SSO user and see the resolved entitlements in '
          'Live state. Store builds reuse the bundled user’s pre-signed token '
          'for connection and refresh. Choose preset 1 for those builds. '
          'Presets 2–4 change the requested entitlements and require local '
          'signing with OCTOPUS_SSO_CLIENT_USER_TOKEN_SECRET.\n\n'
          'After Disconnect, a forced-login community re-establishes a '
          'guest session — shown as "Connected (guest)" on both platforms '
          '(iOS reports the guest flag since native SDK 1.12.6).',
      resultTestId: 'connection-result',
      catalogParams: const {
        'user': 'OctopusUser — the demo SSO user configured in Settings',
      },
      liveState: KeyValueCard(
        title: 'Live state',
        rows: [
          ('connectionState', _connectionLabel(app.connectionState)),
          ('isUserConnected', app.userConnected.toString()),
          ('User id', app.effectiveUserId),
          ('SSO token source', demoUserTokenSource),
          (
            'Requested entitlements',
            app.currentEntitlements.isEmpty
                ? '— (none)'
                : (app.currentEntitlements.toList()..sort()).join(', '),
          ),
          (
            'SDK profile entitlements',
            app.profile == null
                ? '— (no profile)'
                : app.profile!.entitlements.isEmpty
                ? '— (empty set)'
                : (app.profile!.entitlements.toList()..sort()).join(', '),
          ),
        ],
      ),
      presets: [
        if (kDebugMode)
          ScenarioPreset(
            testId: 'qa-preset-connection-invalid-token',
            label: 'Debug · Refuse a malformed demo token',
            onRun: (setResult) async {
              try {
                // A synthetic subject and a deliberately invalid token; no
                // injected credential or demo user token is read or replaced.
                final result = await app.octopus.connectUser(
                  userId: 'demo-invalid-token',
                  tokenProvider: () async => 'not-a-jwt',
                );
                final failure = describeConnectUserFailure(result);
                setResult(
                  failure ?? 'Unexpected success for the malformed token.',
                  isError: true,
                );
              } catch (e) {
                setResult('connectUser failed: $e', isError: true);
              }
            },
          ),
        ScenarioPreset(
          testId: 'qa-preset-connection-1',
          label: 'connectUser() · Execute',
          onRun: (setResult) async {
            final userId = app.effectiveUserId;
            try {
              final result = await app.connectDemoUser(entitlements: const {});
              final failure = describeConnectUserFailure(result);
              if (failure != null) {
                setResult(failure, isError: true);
                return;
              }
              setResult(
                'connectUser("$userId") done with no entitlements — '
                'see Live state.',
              );
            } catch (e) {
              setResult('connectUser failed: $e', isError: true);
            }
          },
        ),
        ScenarioPreset(
          testId: 'qa-preset-connection-2',
          label: 'Preset 2 · Connect as Premium',
          onRun: (setResult) async {
            final userId = app.effectiveUserId;
            try {
              final result = await app.connectDemoUser(
                entitlements: const {'customer:premium'},
              );
              final failure = describeConnectUserFailure(result);
              if (failure != null) {
                setResult(failure, isError: true);
                return;
              }
              setResult(
                'connectUser("$userId") done with [customer:premium] '
                '— SDK profile entitlements (below) reflects the BE-resolved '
                'set after re-connect.',
              );
            } catch (e) {
              setResult('connectUser failed: $e', isError: true);
            }
          },
        ),
        ScenarioPreset(
          testId: 'qa-preset-connection-3',
          label: 'Preset 3 · Connect as Moderator',
          onRun: (setResult) async {
            final userId = app.effectiveUserId;
            try {
              final result = await app.connectDemoUser(
                entitlements: const {'customer:moderator'},
              );
              final failure = describeConnectUserFailure(result);
              if (failure != null) {
                setResult(failure, isError: true);
                return;
              }
              setResult(
                'connectUser("$userId") done with [customer:moderator].',
              );
            } catch (e) {
              setResult('connectUser failed: $e', isError: true);
            }
          },
        ),
        ScenarioPreset(
          testId: 'qa-preset-connection-4',
          label: 'Preset 4 · Connect as Premium + Moderator',
          onRun: (setResult) async {
            final userId = app.effectiveUserId;
            try {
              final result = await app.connectDemoUser(
                entitlements: const {'customer:premium', 'customer:moderator'},
              );
              final failure = describeConnectUserFailure(result);
              if (failure != null) {
                setResult(failure, isError: true);
                return;
              }
              setResult('connectUser("$userId") done with both entitlements.');
            } catch (e) {
              setResult('connectUser failed: $e', isError: true);
            }
          },
        ),
        ScenarioPreset(
          testId: 'qa-preset-connection-5',
          label: 'disconnectUser() · Execute',
          onRun: (setResult) async {
            try {
              await app.disconnectUser();
              setResult(
                'disconnectUser done — see Live state (a forced-login '
                'community re-establishes a guest).',
              );
            } catch (e) {
              setResult('disconnectUser failed: $e', isError: true);
            }
          },
        ),
      ],
    );
  }
}
