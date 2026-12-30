import 'dart:convert';

import 'package:hiddify/hiddifycore/generated/v2/hcore/hcore.pb.dart';

const preTunSsoMetadata = {'x-hiddify-pre-tun-sso': '1'};
const preTunSsoReloadRefused = 'FortiGate pre-VPN sign-in: disconnect before changing settings';
const preTunSsoActivated = 'FortiGate pre-VPN routes activated';

/// This is only an offer based on unprotected, core-normalized JSON. The core must reject an
/// opted-in Start if the effective config (after settings, chains and routing) is not eligible.
String? fortinetSsoTag(String normalized) {
  try {
    final config = jsonDecode(normalized);
    if (config is! Map || config['endpoints'] is! List) return null;
    final candidates = (config['endpoints'] as List).whereType<Map>().where(
      (endpoint) => endpoint['type'] == 'openconnect' && endpoint['flavor'] == 'fortinet',
    );
    if (candidates.length != 1) return null;
    final endpoint = candidates.single;
    final tls = endpoint['tls'];
    final serverValue = endpoint['server'];
    final server = serverValue is String ? Uri.tryParse(serverValue) : null;
    if (server == null ||
        server.scheme != 'https' ||
        server.host.isEmpty ||
        server.authority.contains('@') ||
        server.path != '/remote/saml/start' ||
        server.hasFragment ||
        endpoint['external_auth_disabled'] == true ||
        endpoint['system'] == true ||
        endpoint['allow_insecure_crypto'] == true ||
        endpoint['token'] != null ||
        ['cookie', 'username', 'password', 'detour'].any((key) => endpoint[key] != null && endpoint[key] != '') ||
        (endpoint['form_entries'] is List && (endpoint['form_entries'] as List).isNotEmpty) ||
        (tls is Map && tls['insecure'] == true)) {
      return null;
    }
    final tag = endpoint['tag'];
    return tag is String && tag.isNotEmpty ? tag : null;
  } on FormatException {
    return null;
  }
}

typedef PreTunSsoChallenge = ({int attempt, OutboundInfo proxy});
