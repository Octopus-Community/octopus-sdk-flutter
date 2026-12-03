import 'dart:convert';

import 'package:crypto/crypto.dart';

/// Host-side client-user-token signer.
///
/// `OctopusSDK.connectUser(tokenProvider:)` calls a host-supplied closure
/// (registered persistently for the connection's lifetime) every time the
/// native SDK needs a fresh user JWT — initial connect, and every refresh
/// (e.g. when `refreshEntitlements()` mints a new JWT with the host's
/// updated entitlement set).
///
/// Distributed builds run this signer at build time. Local development
/// builds can also sign on device. A production host obtains its user JWT
/// from a trusted backend.
class ClientUserTokenSigner {
  /// Encodes a user JWT with the supplied claims and expiry.
  ///
  /// iOS parity (`TokenProvider.swift` `getClientUserToken`):
  /// - Header literal `{"alg":"HS256","typ":"JWT"}`.
  /// - Payload `{"sub": userId, "exp": exp, "entitlements": [...]}` —
  ///   `entitlements` is iOS-spelled the same way (no snake_case
  ///   `convertToSnakeCase` is set on this encoder, so `sub`/`exp`/
  ///   `entitlements` go through verbatim — same as Dart).
  /// - URL-safe base64 without padding (RFC 7515 §2).
  /// - HMAC-SHA256 over `header.payload` keyed by the UTF-8 bytes of the
  ///   secret.
  /// - Entitlements list is sorted (alphabetical) so two semantically equal
  ///   sets produce the same JWT bytes — mirrors iOS's
  ///   `currentEntitlements.map(\.rawValue).sorted()` in `AppUserManager`.
  static String signWith({
    required String secret,
    required String userId,
    required Set<String> entitlements,
    required int exp,
  }) {
    final headerJson = '{"alg":"HS256","typ":"JWT"}';
    final sortedEntitlements = entitlements.toList()..sort();
    final payloadJson = jsonEncode({
      'sub': userId,
      'exp': exp,
      'entitlements': sortedEntitlements,
    });

    final headerB64 = _b64UrlNoPad(utf8.encode(headerJson));
    final payloadB64 = _b64UrlNoPad(utf8.encode(payloadJson));
    final toSign = utf8.encode('$headerB64.$payloadB64');

    final hmac = Hmac(sha256, utf8.encode(secret));
    final signatureB64 = _b64UrlNoPad(hmac.convert(toSign).bytes);

    return '$headerB64.$payloadB64.$signatureB64';
  }

  static String _b64UrlNoPad(List<int> bytes) {
    final s = base64Url.encode(bytes);
    final pad = s.indexOf('=');
    return pad == -1 ? s : s.substring(0, pad);
  }
}
