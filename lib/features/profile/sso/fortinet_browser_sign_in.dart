import 'dart:async';
import 'dart:io';

import 'package:hiddify/hiddifycore/generated/v2/hcore/hcore.pb.dart';

/// Receives Fortinet's HTTP loopback redirect from a browser outside the app.
class FortinetBrowserSignIn {
  FortinetBrowserSignIn._(this._url, this.port, this._prefix, this._expectedId);

  static const _host = '127.0.0.1';
  static const _defaultPort = 8020;
  static const _barePrefix = 'http://$_host:';
  static final _explicitPrefix = RegExp(
    r'^http://127\.0\.0\.1:([1-9][0-9]{0,4})(?:/(?:\?id=([A-Za-z0-9-]+))?)?$',
  );
  static final _nonIdCharacter = RegExp('[^A-Za-z0-9-]');

  final Uri _url;
  final int port;
  final String _prefix;
  final String? _expectedId;
  final _result = Completer<AuthBrowserResult?>();
  bool _started = false;
  bool _accepted = false;

  /// Only a single loopback redirect can be received; other sign-ins still need the embedded browser.
  static FortinetBrowserSignIn? fromChallenge(AuthBrowser request) {
    if (request.callbackPrefixes.length != 1 ||
        request.finalUrl.isNotEmpty ||
        request.cookies.isNotEmpty ||
        request.earlyCookies.isNotEmpty ||
        request.headers.isNotEmpty ||
        request.alternativeHeaders.isNotEmpty) {
      return null;
    }
    final url = Uri.tryParse(request.url);
    if (url == null ||
        url.scheme != 'https' ||
        url.host.isEmpty ||
        url.authority.contains('@') ||
        url.path != '/remote/saml/start' ||
        url.hasFragment) {
      return null;
    }

    final prefix = request.callbackPrefixes.single;
    if (prefix == _barePrefix) return FortinetBrowserSignIn._(url, _defaultPort, prefix, null);
    final match = _explicitPrefix.firstMatch(prefix);
    if (match == null || Uri.tryParse(prefix)?.toString() != prefix) return null;
    final port = int.parse(match[1]!);
    if (port < 1024 || port > 65535) return null;
    final expectedId = match[2];
    if (expectedId != null && !_validId(expectedId)) return null;
    return FortinetBrowserSignIn._(url, port, prefix, expectedId);
  }

  // Match the Fortinet core's callback grammar before consuming the one accepted redirect.
  static bool _validId(String id) => id.isNotEmpty && id.length <= 1023 && !_nonIdCharacter.hasMatch(id);

  /// Binds before launching. The listener belongs to this challenge, not to the app's proxy stream or lifecycle.
  Future<AuthBrowserResult?> run(Future<bool> Function(Uri) launch) async {
    if (_started) throw StateError('The sign-in listener has already run');
    _started = true;
    if (_result.isCompleted) return null;
    final server = await HttpServer.bind(InternetAddress.loopbackIPv4, port);
    try {
      if (_result.isCompleted) return null;
      server.listen(_receive, onError: (Object _) => _listenerFailed(), onDone: _listenerFailed);
      // Also stop on cancellation if the platform hasn't yet answered the launch request.
      return await Future.any([
        _result.future,
        Future.sync(() => launch(_url)).then((opened) {
          if (!opened) throw StateError('The external browser did not open');
          return _result.future;
        }),
      ]);
    } finally {
      cancel();
      await server.close(force: true);
    }
  }

  void cancel() {
    if (!_result.isCompleted) _result.complete(null);
  }

  void _listenerFailed() {
    if (!_result.isCompleted) _result.completeError(StateError('The sign-in listener stopped'));
  }

  void _receive(HttpRequest request) {
    final result = _accepted || _result.isCompleted ? null : _callback(request);
    if (result != null) _accepted = true;
    final response = request.response
      ..persistentConnection = false
      // A 204 leaves the browser's current page open instead of displaying the callback URL.
      ..statusCode = result == null ? HttpStatus.notFound : HttpStatus.noContent;
    response.headers
      ..set(HttpHeaders.cacheControlHeader, 'no-store')
      ..set('Referrer-Policy', 'no-referrer');
    unawaited(_respond(response, result));
  }

  AuthBrowserResult? _callback(HttpRequest request) {
    final authority = '$_host:$port';
    final target = request.uri;
    if (request.method != 'GET' ||
        request.headers[HttpHeaders.hostHeader]?.singleOrNull != authority ||
        target.hasScheme ||
        target.hasAuthority ||
        target.hasFragment ||
        target.path != '/') {
      return null;
    }

    // Build the absolute URL without trusting proxy headers. The gateway normally provides the opaque ID only
    // here; the core (which has the waiting login) exchanges it, not the app's HTTP listener.
    final finalUrl = 'http://$authority$target';
    if (!finalUrl.startsWith(_prefix) || target.query.contains(';')) return null;
    try {
      final query = target.queryParametersAll;
      final id = query.length == 1 ? query['id']?.singleOrNull : null;
      if (id == null || !_validId(id) || (_expectedId != null && id != _expectedId)) return null;
    } on FormatException {
      return null;
    }
    return AuthBrowserResult(finalUrl: finalUrl);
  }

  Future<void> _respond(HttpResponse response, AuthBrowserResult? result) async {
    try {
      await response.close().timeout(const Duration(seconds: 1));
    } catch (_) {
      // The browser may already have disconnected; don't log the request or discard an accepted callback.
    }
    if (result != null && !_result.isCompleted) _result.complete(result);
  }
}
