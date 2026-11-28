'use strict';

// Builds the device-side self-update package: a tar.zst whose `tekit/current/` directory is the
// next release. The App unpacks it and streams the four files to teksystemd through the update RPC.

const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const { spawnSync } = require('node:child_process');
const { analyzeApk } = require(path.join(__dirname, '..', '..', 'boot', 'catalog', 'src', 'apk.js'));

const root = path.join(__dirname, '..', '..');
const apk = path.join(root, 'android', 'app', 'build', 'outputs', 'apk', 'release', 'app-release.apk');
const rootd = path.join(root, 'android', 'daemon', 'build', 'native', 'arm64-v8a', 'tekrootd');
const outputDir = path.join(root, 'develop', 'release', 'out');
const archive = path.join(outputDir, 'tekit-update.tar.zst');
const staging = path.join(outputDir, '.update-staging');
const current = path.join(staging, 'tekit', 'current');

if (!fs.existsSync(apk)) throw new Error(`APK is missing: ${apk}; run: node build.js android`);
if (!fs.existsSync(rootd)) throw new Error(`tekrootd is missing: ${rootd}; run: node build.js android`);

const metadata = analyzeApk(apk);
if (!metadata.signature) throw new Error('the release APK is not signed; the updater requires a signature');

fs.rmSync(staging, { recursive: true, force: true });
fs.mkdirSync(current, { recursive: true });

fs.copyFileSync(apk, path.join(current, 'tekit.apk'));
fs.copyFileSync(rootd, path.join(current, 'tekrootd'));
fs.chmodSync(path.join(current, 'tekrootd'), 0o755);
fs.writeFileSync(
    path.join(current, 'teksystemd'),
    [
        '#!/system/bin/sh',
        'main=app.tekit.daemon.daemon.TekdaemonMain',
        '[ "$1" = boot ] && { main=app.tekit.daemon.boot.TekbootMain; shift; }',
        // Keep the JVM output where the installer can fetch it when bootstrap stalls. The file is
        // per uid because the engineering-mode shell may run as root or as the shell user.
        'log=/data/local/tmp/tekit/state/teksystemd-$(id -u).log',
        'echo "[$(date)] start arg=$1 uid=$(id -u)" >>"$log" 2>/dev/null || true',
        'if : >>"$log" 2>/dev/null; then',
        '    exec /system/bin/app_process -Djava.class.path=/data/local/tmp/tekit/current/tekit.apk /system/bin --nice-name=teksystemd "$main" "$@" >>"$log" 2>&1',
        'fi',
        'exec /system/bin/app_process -Djava.class.path=/data/local/tmp/tekit/current/tekit.apk /system/bin --nice-name=teksystemd "$main" "$@"',
        '',
    ].join('\n'),
    { mode: 0o755 },
);
fs.writeFileSync(
    path.join(current, 'version.json'),
    `${JSON.stringify({
        versionCode: metadata.versionCode,
        versionName: metadata.versionName,
        apkMd5: crypto.createHash('md5').update(fs.readFileSync(apk)).digest('hex'),
        signature: metadata.signature,
    }, null, 2)}\n`,
);

fs.rmSync(archive, { force: true });
const result = spawnSync('tar', ['--zstd', '-cf', archive, '-C', staging, 'tekit'], {
    cwd: root,
    stdio: 'inherit',
});
if (result.error) throw result.error;
if (result.status !== 0) throw new Error(`tar exited with ${result.status}`);
fs.rmSync(staging, { recursive: true, force: true });
console.log(`update package: ${archive}`);
console.log(`  version ${metadata.versionCode} / ${metadata.versionName}`);
