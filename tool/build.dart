// One-command build for SPCB Guide (offline bank reference app).
//   dart tool/build.dart   → creates the Flutter/Android project, applies the app code, builds SPCB-Guide.apk
// Needs: Flutter SDK + Android SDK + JDK 17 (GitHub Actions has all of these).

import 'dart:io';

const org = 'com.shivam';
const name = 'spcbguide';

late final Directory root;
late final Directory app;

Future<void> main(List<String> args) async {
  root = File.fromUri(Platform.script).parent.parent;
  app = Directory(_p([root.path, 'build_app', name]));

  if (!File(_p([app.path, 'pubspec.yaml'])).existsSync()) {
    await _run('flutter', ['create', '--org', org, '--project-name', name, '--platforms', 'android', app.path]);
  }

  _log('Applying SPCB Guide code');
  _copyDir(Directory(_p([root.path, 'overlay'])), app);
  final test = Directory(_p([app.path, 'test']));
  if (test.existsSync()) test.deleteSync(recursive: true);
  _patchGradle();

  // CI passes BUILD_NUMBER → version 1.0.<n>.
  final bn = Platform.environment['BUILD_NUMBER'];
  await _run('flutter', [
    'build', 'apk', '--release',
    if (bn != null && bn.isNotEmpty) ...['--build-number', bn, '--build-name', '1.0.$bn'],
  ], cwd: app.path);

  final apk = File(_p([app.path, 'build', 'app', 'outputs', 'flutter-apk', 'app-release.apk']));
  final dist = Directory(_p([root.path, 'dist']))..createSync();
  apk.copySync(_p([dist.path, 'SPCB-Guide.apk']));
  _log('Done: ${_p([dist.path, 'SPCB-Guide.apk'])}');
}

void _patchGradle() {
  final kts = File(_p([app.path, 'android', 'app', 'build.gradle.kts']));
  final groovy = File(_p([app.path, 'android', 'app', 'build.gradle']));
  final isKts = kts.existsSync();
  final file = isKts ? kts : groovy;
  var s = file.readAsStringSync();
  if (s.contains('androidx.webkit')) {
    _log('Gradle already patched');
    return;
  }

  s = s.replaceAll(RegExp(r'minSdk\s*=\s*flutter\.minSdkVersion'), 'minSdk = 24');
  s = s.replaceAll(RegExp(r'minSdkVersion\s+flutter\.minSdkVersion'), 'minSdkVersion 24');

  // Optional permanent signing key (CI secrets). Without it a temporary key is used.
  final block = isKts
      ? '    signingConfigs {\n'
          '        create("spcb") {\n'
          '            val ks = System.getenv("SPCB_KEYSTORE")\n'
          '            if (ks != null) {\n'
          '                storeFile = file(ks)\n'
          '                storePassword = System.getenv("SPCB_KEY_PASSWORD")\n'
          '                keyAlias = "vidgrab"\n'
          '                keyPassword = System.getenv("SPCB_KEY_PASSWORD")\n'
          '            }\n'
          '        }\n'
          '    }\n\n'
          '    lint {\n        checkReleaseBuilds = false\n        abortOnError = false\n    }\n\n'
      : '    signingConfigs {\n'
          '        spcb {\n'
          '            if (System.getenv("SPCB_KEYSTORE") != null) {\n'
          '                storeFile file(System.getenv("SPCB_KEYSTORE"))\n'
          '                storePassword System.getenv("SPCB_KEY_PASSWORD")\n'
          '                keyAlias "vidgrab"\n'
          '                keyPassword System.getenv("SPCB_KEY_PASSWORD")\n'
          '            }\n'
          '        }\n'
          '    }\n\n'
          '    lintOptions {\n        checkReleaseBuilds false\n        abortOnError false\n    }\n\n';
  final bt = s.indexOf(RegExp(r'^\s*buildTypes\s*\{', multiLine: true));
  if (bt < 0) throw 'Could not find buildTypes in ${file.path}';
  s = s.substring(0, bt) + block + s.substring(bt);

  if (isKts) {
    s = s.replaceFirst('signingConfig = signingConfigs.getByName("debug")',
        'signingConfig = if (System.getenv("SPCB_KEYSTORE") != null) signingConfigs.getByName("spcb") else signingConfigs.getByName("debug")\n'
        '            isMinifyEnabled = false\n            isShrinkResources = false');
  } else {
    s = s.replaceFirst('signingConfig signingConfigs.debug',
        'signingConfig System.getenv("SPCB_KEYSTORE") != null ? signingConfigs.spcb : signingConfigs.debug\n'
        '            minifyEnabled false\n            shrinkResources false');
  }

  s += isKts
      ? '\ndependencies {\n    implementation("androidx.webkit:webkit:1.12.1")\n    implementation("androidx.core:core:1.13.1")\n}\n'
      : '\ndependencies {\n    implementation "androidx.webkit:webkit:1.12.1"\n    implementation "androidx.core:core:1.13.1"\n}\n';

  file.writeAsStringSync(s);
  _log('Patched ${file.path}');
}

void _copyDir(Directory src, Directory dst) {
  for (final e in src.listSync(recursive: true)) {
    if (e is! File) continue;
    final rel = e.path.substring(src.path.length + 1);
    final target = File(_p([dst.path, rel]));
    target.parent.createSync(recursive: true);
    e.copySync(target.path);
  }
}

Future<void> _run(String cmd, List<String> args, {String? cwd}) async {
  _log('$cmd ${args.join(' ')}');
  final p = await Process.start(cmd, args,
      workingDirectory: cwd, runInShell: true, mode: ProcessStartMode.inheritStdio);
  final code = await p.exitCode;
  if (code != 0) {
    stderr.writeln('\n✖ "$cmd ${args.join(' ')}" failed with exit code $code');
    exit(code);
  }
}

String _p(List<String> parts) => parts.join(Platform.pathSeparator);
void _log(String m) => stdout.writeln('\n▶ $m');
