import 'dart:async';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:hiddify/features/profile/sso/fortinet_browser_sign_in.dart';
import 'package:hiddify/hiddifycore/generated/v2/hcore/hcore.pb.dart';

const _signInUrl = 'https://vpn.example.test/remote/saml/start?redirect=1';
const _loopbackPrefix = 'http://127.0.0.1:';

AuthBrowser _challenge([String prefix = _loopbackPrefix]) => AuthBrowser(url: _signInUrl, callbackPrefixes: [prefix]);

Future<int> _availablePort([int requested = 0]) async {
  final socket = await ServerSocket.bind(InternetAddress.loopbackIPv4, requested);
  final port = socket.port;
  await socket.close();
  return port;
}

void main() {
  test('only opens compatible loopback-only challenges with an HTTPS sign-in', () {
    expect(FortinetBrowserSignIn.fromChallenge(_challenge())?.port, 8020);
    expect(FortinetBrowserSignIn.fromChallenge(_challenge('${_loopbackPrefix}8920'))?.port, 8920);

    for (final challenge in [
      _challenge()..url = 'http://vpn.example.test/remote/saml/start',
      _challenge()..url = 'https://credentials@vpn.example.test/remote/saml/start',
      _challenge()..url = 'https://vpn.example.test/sign-in',
      _challenge()..callbackPrefixes.add('hiddify://sign-in'),
      _challenge()..cookies.add('token'),
      _challenge()..earlyCookies.add('error'),
      _challenge()..headers.add('token'),
      _challenge()..alternativeHeaders.add('token'),
      _challenge()..finalUrl = 'https://vpn.example.test/done',
      _challenge('hiddify://sign-in'),
      _challenge('https://vpn.example.test/done'),
      _challenge('https://127.0.0.1:8020/'),
      _challenge('http://localhost:8020/'),
      _challenge('http://127.0.0.1.evil.test:8020/'),
      _challenge('http://127.0.0.1:8020@evil.test/'),
      _challenge('${_loopbackPrefix}0/'),
      _challenge('${_loopbackPrefix}65536/'),
      _challenge('${_loopbackPrefix}8020//callback'),
      _challenge('${_loopbackPrefix}8020/#fragment'),
      _challenge('${_loopbackPrefix}8020/?something-else='),
    ]) {
      expect(FortinetBrowserSignIn.fromChallenge(challenge), isNull);
    }
  });

  test('binds before launch, rejects unrelated requests, and releases port after the valid callback', () async {
    final port = await _availablePort();
    final origin = '$_loopbackPrefix$port';
    final signIn = FortinetBrowserSignIn.fromChallenge(_challenge(origin))!;
    final launching = Completer<Uri>();
    final opened = Completer<bool>();
    final running = signIn.run((url) {
      launching.complete(url);
      return opened.future;
    });
    addTearDown(signIn.cancel);
    expect(await launching.future, Uri.parse(_signInUrl));
    await expectLater(signIn.run((_) async => fail('launched twice')), throwsStateError);

    final client = HttpClient()..findProxy = (_) => 'DIRECT';
    addTearDown(() => client.close(force: true));

    Future<int> status(String target, {String method = 'GET', String? host, String? forwardedHost}) async {
      final request = await client.openUrl(method, Uri.parse('$origin$target'));
      if (host != null) request.headers.set(HttpHeaders.hostHeader, host);
      if (forwardedHost != null) request.headers.set('X-Forwarded-Host', forwardedHost);
      final response = await request.close();
      expect(response.headers.value(HttpHeaders.cacheControlHeader), 'no-store');
      await response.drain<void>();
      return response.statusCode;
    }

    expect(await status('/favicon.ico?id=unrelated'), HttpStatus.notFound);
    expect(await status('/'), HttpStatus.notFound);
    expect(await status('/?id='), HttpStatus.notFound);
    expect(await status('/?id=%20'), HttpStatus.notFound);
    expect(await status('/?id=token%0A'), HttpStatus.notFound);
    expect(await status('/?id=%FF'), HttpStatus.notFound);
    expect(await status('/?id=first&id=second'), HttpStatus.notFound);
    expect(await status('/?id=first&%69d=second'), HttpStatus.notFound);
    expect(await status('/?id=first;id=second'), HttpStatus.notFound);
    expect(await status('/?id=first&extra=1'), HttpStatus.notFound);
    expect(await status('/?id=test%2B%2F%3D'), HttpStatus.notFound);
    expect(await status('/?id=${'a' * 1024}'), HttpStatus.notFound);
    expect(await status('/?id=unrelated', method: 'POST'), HttpStatus.notFound);
    expect(
      await status('/?id=unrelated', host: 'elsewhere.test:$port', forwardedHost: '127.0.0.1:$port'),
      HttpStatus.notFound,
    );
    expect(await status('/?id=unrelated', host: '127.0.0.1:${port - 1}'), HttpStatus.notFound);

    expect(await status('/?id=test-123'), HttpStatus.noContent);
    final result = await running;
    expect(result?.finalUrl, '$origin/?id=test-123');
    expect(await _availablePort(port), port);
    opened.complete(true);
  });

  test('checks the exact path and any ID pinned in an explicit callback prefix', () async {
    final port = await _availablePort();
    final origin = '$_loopbackPrefix$port';
    final signIn = FortinetBrowserSignIn.fromChallenge(_challenge('$origin/?id=expected'))!;
    final launching = Completer<void>();
    final running = signIn.run((_) async {
      launching.complete();
      return true;
    });
    addTearDown(signIn.cancel);
    await launching.future;

    final client = HttpClient()..findProxy = (_) => 'DIRECT';
    addTearDown(() => client.close(force: true));
    for (final target in ['/callback?id=expected', '/?id=expectedSuffix', '/?id=wrong']) {
      final response = await (await client.getUrl(Uri.parse('$origin$target'))).close();
      await response.drain<void>();
      expect(response.statusCode, HttpStatus.notFound);
    }

    final response = await (await client.getUrl(Uri.parse('$origin/?id=expected'))).close();
    await response.drain<void>();
    expect(response.statusCode, HttpStatus.noContent);
    expect((await running)?.finalUrl, '$origin/?id=expected');
  });

  test('cancellation during bind stops launch and releases the port', () async {
    final port = await _availablePort();
    final signIn = FortinetBrowserSignIn.fromChallenge(_challenge('$_loopbackPrefix$port'))!;
    final running = signIn.run((_) async => fail('launched after cancellation'));
    signIn.cancel();
    expect(await running, isNull);
    expect(await _availablePort(port), port);
  });

  test('cancellation does not wait for or relay a late launch error', () async {
    final port = await _availablePort();
    final signIn = FortinetBrowserSignIn.fromChallenge(_challenge('$_loopbackPrefix$port'))!;
    final launching = Completer<void>();
    final opened = Completer<bool>();
    final running = signIn.run((_) {
      launching.complete();
      return opened.future;
    });
    await launching.future;
    signIn.cancel();
    expect(await running, isNull);
    expect(await _availablePort(port), port);
    opened.completeError(StateError('late browser error'));
  });

  test('does not launch if the callback port cannot be bound', () async {
    final blocker = await ServerSocket.bind(InternetAddress.loopbackIPv4, 0);
    addTearDown(blocker.close);
    final signIn = FortinetBrowserSignIn.fromChallenge(_challenge('$_loopbackPrefix${blocker.port}'))!;
    await expectLater(signIn.run((_) async => fail('launched after bind failure')), throwsA(isA<SocketException>()));
  });

  test('a failed launch releases the callback port for the next sign-in', () async {
    final port = await _availablePort();
    final signIn = FortinetBrowserSignIn.fromChallenge(_challenge('$_loopbackPrefix$port'))!;
    await expectLater(signIn.run((_) async => false), throwsStateError);
    expect(await _availablePort(port), port);
  });
}
