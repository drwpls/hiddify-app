import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:hiddify/hiddifycore/pre_tun_sso.dart';

void main() {
  const fortinet = {
    'type': 'openconnect',
    'flavor': 'fortinet',
    'tag': 'sso',
    'server': 'https://gateway.example/remote/saml/start?foo=bar',
  };
  String profile(List<Map<String, Object?>> endpoints) => jsonEncode({'endpoints': endpoints});

  test('only a recognized FortiGate browser endpoint is offered', () {
    expect(fortinetSsoTag(profile([fortinet])), 'sso');
    expect(
      fortinetSsoTag(
        profile([
          fortinet,
          {...fortinet, 'tag': 'sso2'},
        ]),
      ),
      isNull,
    );
    expect(
      fortinetSsoTag(
        profile([
          {'type': 'vless', 'tag': 'vless'},
        ]),
      ),
      isNull,
    );
    expect(
      fortinetSsoTag(
        profile([
          {...fortinet, 'flavor': 'anyconnect'},
        ]),
      ),
      isNull,
    );
    expect(
      fortinetSsoTag(
        profile([
          {...fortinet, 'server': 'https://gateway.example/'},
        ]),
      ),
      isNull,
    );
    expect(fortinetSsoTag('not normalized JSON'), isNull);
  });

  test('does not offer undirected, insecure or credential-based starts', () {
    const overrides = [
      {'server': 'http://gateway.example/remote/saml/start'},
      {'server': 'https://user@gateway.example/remote/saml/start'},
      {'server': 'https://gateway.example/remote/saml/start#x'},
      {'detour': 'another-proxy'},
      {
        'tls': {'insecure': true},
      },
      {'allow_insecure_crypto': true},
      {'cookie': 'placeholder'},
      {'username': 'placeholder'},
      {'external_auth_disabled': true},
      {'system': true},
    ];
    for (final override in overrides) {
      expect(
        fortinetSsoTag(
          profile([
            {...fortinet, ...override},
          ]),
        ),
        isNull,
        reason: '$override',
      );
    }
  });
}
