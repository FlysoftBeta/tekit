#!/usr/bin/env node
'use strict';

// Builds the signed tekit release and one composite tekit.tar.zst under develop/release/out.
// The archive carries the pure-JS boot suite (installer + rewriter), the signed update APK, the
// combined rewriter PEM, the example configs, a package README and checksums. It never uploads and
// holds no credentials: the signing key and its passwords stay in the gitignored
// develop/release/keystore.properties.

const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');
const { buildPackageOutput } = require('./package-output');

const projectRoot = path.join(__dirname, '..', '..');
const bootRoot = path.join(projectRoot, 'boot');
const releaseDir = path.join(projectRoot, 'app', 'build', 'outputs', 'apk', 'release');
const metadataFile = path.join(releaseDir, 'output-metadata.json');
const keystorePropertiesFile = path.join(projectRoot, 'develop', 'release', 'keystore.properties');
const rewriterCertFile = path.join(projectRoot, 'develop', 'release', 'cert', 'iflytek.pem');
const outDir = path.join(projectRoot, 'develop', 'release', 'out');
const packageLock = path.join(projectRoot, 'develop', 'release', 'package.lock');
const logDir = path.join(projectRoot, 'build', 'release-logs');
const stagingDir = path.join(projectRoot, 'build', 'release-package');
const verifyDir = path.join(projectRoot, 'build', 'release-verify');
const packageName = 'tekit';
const packageRoot = path.join(stagingDir, packageName);
const buildToolsVersion = '37.0.0';
const volumeSize = 90 * 1024 * 1024;

// The staged boot suite: no tests, no node_modules, no local boot/config, no build output.
const BOOT_EXCLUDED_DIRECTORIES = new Set(['test', 'node_modules', 'config', 'build', 'coverage']);
const BOOT_DIRECTORIES = ['installer', 'rewriter', 'scripts'];

function fail(message) {
    throw new Error(message);
}

function quote(value) {
    return `"${String(value).replace(/"/g, '""')}"`;
}

function resolveJavaHome() {
    const configured = process.env.JAVA_HOME;
    const candidate = configured && configured.trim() !== ''
        ? configured
        : 'C:\\Program Files\\Android\\Android Studio\\jbr';
    if (!fs.existsSync(path.join(candidate, 'bin', 'java.exe'))) {
        fail(`JAVA_HOME is not an Android Studio JDK: ${candidate}`);
    }
    return candidate;
}

let javaHome;
let env;

/** Runs a command through the shell with inherited stdio; returns its exit status. */
function run(commandLine, cwd = projectRoot) {
    const result = spawnSync(commandLine, { cwd, stdio: 'inherit', shell: true, env });
    if (result.error) {
        fail(`cannot run ${commandLine}: ${result.error.message}`);
    }
    return result.status;
}

/** Runs a command with stdout/stderr redirected to a log file, prints it and returns both. */
function capture(commandLine, label, cwd = projectRoot) {
    const logFile = path.join(logDir, `${label}.log`);
    const status = run(`${commandLine} > ${quote(logFile)} 2>&1`, cwd);
    const output = fs.existsSync(logFile) ? fs.readFileSync(logFile, 'utf8') : '';
    process.stdout.write(output);
    return { status, output };
}

function readLocalSdkDir() {
    const file = path.join(projectRoot, 'local.properties');
    if (!fs.existsSync(file)) {
        return null;
    }
    const match = fs.readFileSync(file, 'utf8')
        .split(/\r?\n/)
        .map((line) => /^\s*sdk\.dir\s*=\s*(.*)$/.exec(line))
        .find(Boolean);
    if (!match) {
        return null;
    }
    const unescaped = match[1].trim()
        .replace(/\\([:= \\])/g, '$1')
        .replace(/\\\\/g, '\\');
    return path.normalize(unescaped);
}

function sdkCandidates() {
    const candidates = [];
    if (process.env.ANDROID_HOME) {
        candidates.push(process.env.ANDROID_HOME);
    }
    if (process.env.ANDROID_SDK_ROOT) {
        candidates.push(process.env.ANDROID_SDK_ROOT);
    }
    const local = readLocalSdkDir();
    if (local) {
        candidates.push(local);
    }
    if (process.env.LOCALAPPDATA) {
        candidates.push(path.join(process.env.LOCALAPPDATA, 'Android', 'Sdk'));
    }
    return candidates;
}

function findApksigner() {
    for (const sdk of sdkCandidates()) {
        const apksigner = path.join(sdk, 'build-tools', buildToolsVersion, 'apksigner.bat');
        if (fs.existsSync(apksigner)) {
            return apksigner;
        }
    }
    fail(
        `cannot find build-tools ${buildToolsVersion} apksigner.bat; set ` +
            'ANDROID_HOME/ANDROID_SDK_ROOT, fix local.properties or install the SDK. Tried: ' +
            (sdkCandidates().join(', ') || '(none)'),
    );
}

function readProperties(file) {
    const properties = new Map();
    for (const raw of fs.readFileSync(file, 'utf8').split(/\r?\n/)) {
        const line = raw.trim();
        if (line === '' || line.startsWith('#')) {
            continue;
        }
        const separator = line.indexOf('=');
        if (separator < 0) {
            fail(`invalid line in ${file}: ${line}`);
        }
        properties.set(line.slice(0, separator).trim(), line.slice(separator + 1).trim());
    }
    return properties;
}

function sha256File(file) {
    return crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex');
}

/** Checks every `sha256sum -c` line in [file] against the files next to it. */
function verifyChecksums(file) {
    const directory = path.dirname(file);
    for (const line of fs.readFileSync(file, 'utf8').split(/\r?\n/)) {
        if (line === '') {
            continue;
        }
        const match = /^([0-9a-f]{64}) {2}(.+)$/.exec(line);
        if (!match) {
            fail(`bad checksum line in ${file}: ${line}`);
        }
        const actual = sha256File(path.join(directory, match[2]));
        if (actual !== match[1]) {
            fail(`checksum mismatch for ${match[2]}: ${actual} != ${match[1]}`);
        }
    }
}

/** Lists every file below [root] as a path relative to it. */
function listFiles(root, relative = '') {
    const directory = relative === '' ? root : path.join(root, relative);
    const files = [];
    for (const entry of fs.readdirSync(directory, { withFileTypes: true })) {
        const child = relative === '' ? entry.name : path.join(relative, entry.name);
        if (entry.isDirectory()) {
            files.push(...listFiles(root, child));
        } else if (entry.isFile()) {
            files.push(child);
        }
    }
    return files;
}

function copyFile(source, destination) {
    fs.mkdirSync(path.dirname(destination), { recursive: true });
    fs.copyFileSync(source, destination);
}

/** The pure-JS entrypoint that turns mock/*.json into rewriter/mock.data.js. */
function buildMocks() {
    const script = path.join(bootRoot, 'scripts', 'build-mocks.js');
    if (!fs.existsSync(script)) {
        fail(`missing mock builder: ${script}`);
    }
    console.log('building boot/rewriter/mock.data.js');
    const result = spawnSync(process.execPath, [script], { cwd: projectRoot, stdio: 'inherit', env });
    if (result.error) {
        fail(`cannot run ${script}: ${result.error.message}`);
    }
    if (result.status !== 0) {
        fail(`${script} exited with ${result.status}`);
    }
    if (!fs.existsSync(path.join(bootRoot, 'rewriter', 'mock.data.js'))) {
        fail('the mock builder did not write boot/rewriter/mock.data.js');
    }
}

function bootReadme(versionName) {
    return [
        '# tekit boot suite',
        '',
        `Pure Node.js host suite bundled with tekit ${versionName}. CommonJS, Node.js >= 20, no`,
        'third-party dependencies. The tools run on the host, not on the device.',
        '',
        '## installer/',
        '',
        '`node boot/installer/index.js` installs the signed `update/tekit.apk` over adb, runs the',
        'on-device `app.tekit.adb.BootstrapMain` helper and waits for `tekit-daemon`. The default APK',
        'is `update/tekit.apk` at the package root. `appConfig` in the installer config is opaque:',
        'the installer passes it through unchanged.',
        '',
        '## rewriter/',
        '',
        '`node boot/rewriter/index.js` answers the OEM MDM mocks, forwards every other request',
        'upstream, and serves the private Boot Network status document on `listen.privatePort`.',
        '`rewriter/mock.data.js` is generated by `scripts/build-mocks.js` at packaging time and is',
        'already present here.',
        '',
        'Configuration examples are in `boot/config.example/`. The combined rewriter PEM is',
        '`cert/iflytek.pem` at the package root. See `../README.txt` for the install and rewriter',
        'commands.',
        '',
    ].join('\n');
}

function stageBootSuite(versionName) {
    const bootStage = path.join(packageRoot, 'boot');
    fs.mkdirSync(bootStage, { recursive: true });
    for (const top of BOOT_DIRECTORIES) {
        const source = path.join(bootRoot, top);
        if (!fs.existsSync(source)) {
            fail(`missing boot suite directory: ${source}`);
        }
        for (const relative of listFiles(source)) {
            const parts = relative.split(path.sep);
            if (parts.some((part) => BOOT_EXCLUDED_DIRECTORIES.has(part))) {
                continue;
            }
            if (top === 'rewriter' && relative === 'package.json') {
                continue;
            }
            copyFile(path.join(source, relative), path.join(bootStage, top, relative));
        }
    }
    const manifest = path.join(bootRoot, 'package.json');
    if (!fs.existsSync(manifest)) {
        fail(`missing boot suite manifest: ${manifest}`);
    }
    copyFile(manifest, path.join(bootStage, 'package.json'));

    const examples = path.join(bootRoot, 'config.example');
    if (!fs.existsSync(examples)) {
        fail(`missing example configs: ${examples}`);
    }
    const exampleFiles = listFiles(examples);
    if (exampleFiles.length === 0) {
        fail(`no example configs in ${examples}`);
    }
    for (const relative of exampleFiles) {
        const source = path.join(examples, relative);
        copyFile(source, path.join(bootStage, 'config.example', relative));
    }

    const sourceReadme = path.join(bootRoot, 'README.md');
    if (fs.existsSync(sourceReadme)) {
        copyFile(sourceReadme, path.join(bootStage, 'README.md'));
    } else {
        fs.writeFileSync(path.join(bootStage, 'README.md'), bootReadme(versionName));
    }
}

// The source tree keeps the combined PEM in the gitignored develop/release directory. The package
// ships it at cert/iflytek.pem, so the staged example and rewriter default must use that path.
function rewriteStagedCertPaths() {
    const exampleFile = path.join(packageRoot, 'boot', 'config.example', 'rewriter.json');
    const example = fs.readFileSync(exampleFile, 'utf8');
    const sourceExampleCert = '../../develop/release/cert/iflytek.pem';
    if (!example.includes(sourceExampleCert)) {
        fail(`the staged rewriter example has no ${sourceExampleCert} path`);
    }
    fs.writeFileSync(exampleFile, example.replace(sourceExampleCert, '../../cert/iflytek.pem'));

    const configFile = path.join(packageRoot, 'boot', 'rewriter', 'config.js');
    const config = fs.readFileSync(configFile, 'utf8');
    const sourceDefault =
        "path.join('..', '..', 'develop', 'release', 'cert', 'iflytek.pem')";
    if (!config.includes(sourceDefault)) {
        fail('the staged rewriter config has no source certificate default');
    }
    const sourceComment =
        '// The combined PEM is a private build input. In the source tree it lives at\n' +
        '// develop/release/cert/iflytek.pem; the release package ships it at cert/iflytek.pem and the\n' +
        '// packaging step rewrites this default. The path is relative to the config directory.';
    const packageComment =
        '// The combined PEM is staged at cert/iflytek.pem in this release package. The path is\n' +
        '// relative to the config directory.';
    if (!config.includes(sourceComment)) {
        fail('the staged rewriter config has no source certificate comment');
    }
    fs.writeFileSync(
        configFile,
        config
            .replace(sourceComment, packageComment)
            .replace(sourceDefault, "path.join('..', '..', 'cert', 'iflytek.pem')"),
    );
}

/** Proves the staged example and the staged default both resolve to the package certificate. */
function verifyStagedRewriterConfig() {
    const exampleFile = path.join(packageRoot, 'boot', 'config.example', 'rewriter.json');
    const configFile = path.join(packageRoot, 'boot', 'rewriter', 'config.js');
    const expected = path.resolve(packageRoot, 'cert', 'iflytek.pem');

    for (const file of [exampleFile, configFile]) {
        const text = fs.readFileSync(file, 'utf8');
        if (text.includes('develop/release') || text.includes('develop\\release')) {
            fail(`the staged package config still points at develop/release: ${file}`);
        }
    }

    const probe = spawnSync(
        process.execPath,
        [
            '-e',
            'const c = require(process.env.TEKIT_REWRITER_CONFIG);' +
                'process.stdout.write(c.loadConfig(process.env.TEKIT_REWRITER_EXAMPLE).cert)',
        ],
        {
            env: {
                ...env,
                TEKIT_REWRITER_CONFIG: configFile,
                TEKIT_REWRITER_EXAMPLE: exampleFile,
            },
            encoding: 'utf8',
        },
    );
    if (probe.error) {
        fail(`cannot probe the staged rewriter example: ${probe.error.message}`);
    }
    if (probe.status !== 0) {
        process.stderr.write(probe.stderr ?? '');
        fail(`the staged rewriter example probe exited with ${probe.status}`);
    }
    if (path.resolve(probe.stdout.trim()) !== expected) {
        fail(`the staged rewriter example resolves ${probe.stdout.trim()}, not ${expected}`);
    }

    const defaultProbe = spawnSync(
        process.execPath,
        [
            '-e',
            'const c = require(process.env.TEKIT_REWRITER_CONFIG);' +
                'process.stdout.write(c.DEFAULT_CERT)',
        ],
        { env: { ...env, TEKIT_REWRITER_CONFIG: configFile }, encoding: 'utf8' },
    );
    if (defaultProbe.error) {
        fail(`cannot probe the staged rewriter default: ${defaultProbe.error.message}`);
    }
    if (defaultProbe.status !== 0) {
        process.stderr.write(defaultProbe.stderr ?? '');
        fail(`the staged rewriter default probe exited with ${defaultProbe.status}`);
    }
    const resolvedDefault = path.resolve(path.dirname(exampleFile), defaultProbe.stdout.trim());
    if (resolvedDefault !== expected) {
        fail(`the staged rewriter default resolves ${resolvedDefault}, not ${expected}`);
    }
}

/** The device and host rewriters share one operator PEM: it ships once at the package root. */
function stageRewriterCertificate() {
    if (!fs.existsSync(rewriterCertFile) || !fs.statSync(rewriterCertFile).isFile()) {
        fail(`missing rewriter certificate: ${rewriterCertFile}`);
    }
    const pem = fs.readFileSync(rewriterCertFile, 'utf8');
    if (pem.trim() === '') {
        fail(`the rewriter certificate is empty: ${rewriterCertFile}`);
    }
    if (!/-----BEGIN (?:RSA |EC |ENCRYPTED )?PRIVATE KEY-----/.test(pem)) {
        fail(`the rewriter certificate has no private key PEM block: ${rewriterCertFile}`);
    }
    if (!/-----BEGIN CERTIFICATE-----/.test(pem)) {
        fail(`the rewriter certificate has no certificate PEM block: ${rewriterCertFile}`);
    }
    const stagedCert = path.join(packageRoot, 'cert', 'iflytek.pem');
    copyFile(rewriterCertFile, stagedCert);
    return stagedCert;
}

/** The signed APK embeds the same PEM for the device rewriter; the release must keep it. */
function verifyApkEmbedsRewriterCertificate(apk) {
    const jar = path.join(javaHome, 'bin', 'jar.exe');
    if (!fs.existsSync(jar)) {
        fail(`cannot find jar.exe in JAVA_HOME: ${jar}`);
    }
    const listed = spawnSync(jar, ['tf', apk], { encoding: 'utf8' });
    if (listed.error) {
        fail(`cannot list ${apk} with jar: ${listed.error.message}`);
    }
    if (listed.status !== 0) {
        process.stderr.write(listed.stderr ?? '');
        fail(`jar tf ${apk} exited with ${listed.status}`);
    }
    const dexEntries = listed.stdout
        .split(/\r?\n/)
        .filter((entry) => /^classes\d*\.dex$/.test(entry));
    if (dexEntries.length === 0) {
        fail(`the release APK has no classes*.dex entries: ${apk}`);
    }
    const dexDir = path.join(projectRoot, 'build', 'release-apk-dex');
    fs.rmSync(dexDir, { recursive: true, force: true });
    fs.mkdirSync(dexDir, { recursive: true });
    const extracted = spawnSync(jar, ['xf', apk, ...dexEntries], { cwd: dexDir });
    if (extracted.error) {
        fail(`cannot extract ${apk} with jar: ${extracted.error.message}`);
    }
    if (extracted.status !== 0) {
        process.stderr.write(extracted.stderr ?? '');
        fail(`jar xf ${apk} exited with ${extracted.status}`);
    }
    const marker = Buffer.from('BEGIN PRIVATE KEY', 'ascii');
    for (const entry of dexEntries) {
        if (fs.readFileSync(path.join(dexDir, entry)).includes(marker)) {
            return;
        }
    }
    fail(`the release APK does not embed the rewriter private key: ${apk}`);
}

/** Release paths must never point at the developer's private scratch directory. */
function verifyNoDevelopTmp(root) {
    for (const relative of listFiles(root)) {
        if (relative === path.join('update', 'tekit.apk')) {
            continue;
        }
        const text = fs.readFileSync(path.join(root, relative), 'utf8');
        if (text.includes('develop/tmp') || text.includes('develop\\tmp')) {
            fail(`the staged package references develop/tmp in ${relative}`);
        }
    }
}

/** The staged boot/installer must resolve the package APK from the package root. */
function verifyInstallerDefaultApk(stagedApk) {
    const configModule = path.join(packageRoot, 'boot', 'installer', 'config.js');
    const probe = spawnSync(
        process.execPath,
        [
            '-e',
            'process.stdout.write(require(process.env.TEKIT_BOOT_INSTALLER_CONFIG).defaultApkPath())',
        ],
        {
            env: { ...env, TEKIT_BOOT_INSTALLER_CONFIG: configModule },
            encoding: 'utf8',
        },
    );
    if (probe.error) {
        fail(`cannot probe the staged installer default APK: ${probe.error.message}`);
    }
    if (probe.status !== 0) {
        process.stderr.write(probe.stderr ?? '');
        fail(`the staged installer default APK probe exited with ${probe.status}`);
    }
    const resolved = path.resolve(probe.stdout.trim());
    if (resolved !== path.resolve(stagedApk)) {
        fail(`the staged installer resolves ${resolved}, not ${stagedApk}`);
    }
}

function writePackageChecksums() {
    const files = [
        'update/tekit.apk',
        'cert/iflytek.pem',
        ...listFiles(path.join(packageRoot, 'boot')).map((relative) =>
            `boot/${relative.split(path.sep).join('/')}`),
    ].sort();
    const lines = files.map(
        (relative) => `${sha256File(path.join(packageRoot, relative))}  ${relative}`,
    );
    const checksumFile = path.join(packageRoot, 'SHA256SUMS');
    fs.writeFileSync(checksumFile, `${lines.join('\n')}\n`);
    verifyChecksums(checksumFile);
    return { checksumFile, count: files.length };
}

function findTar() {
    const systemRoot = process.env.SystemRoot ?? 'C:\\Windows';
    const systemTar = path.join(systemRoot, 'System32', 'tar.exe');
    if (fs.existsSync(systemTar)) {
        return systemTar;
    }
    const probe = spawnSync('tar', ['--version'], { encoding: 'utf8' });
    if (!probe.error && probe.status === 0) {
        console.log('Windows bsdtar is missing; falling back to tar on PATH');
        return 'tar';
    }
    fail(`no usable tar: ${systemTar} is missing and tar is not on PATH`);
}

function tarList(tar, archive) {
    const result = spawnSync(tar, ['-tf', archive], { encoding: 'utf8' });
    if (result.error) {
        fail(`cannot run ${tar}: ${result.error.message}`);
    }
    if (result.status !== 0) {
        process.stderr.write(result.stderr ?? '');
        fail(`${tar} -tf ${archive} exited with ${result.status}`);
    }
    return result.stdout.split(/\r?\n/).filter((entry) => entry !== '');
}

function packArchive(tar, archive) {
    const packed = spawnSync(
        tar,
        ['-c', '-f', archive, '--zstd', '-C', stagingDir, packageName],
        { stdio: 'inherit', env },
    );
    if (packed.error) {
        fail(`cannot run ${tar}: ${packed.error.message}`);
    }
    if (packed.status !== 0) {
        fail(`${tar} exited with ${packed.status}`);
    }
}

/**
 * Gitee rejects attachments above 100 MB, so the same archive is also split into numbered volumes.
 * GitHub keeps the whole archive; Gitee gets the volumes and their own checksum file.
 */
function writeVolumes(volumesDir, archivePath, archiveName, archiveSha256) {
    fs.mkdirSync(volumesDir);
    const names = [];
    const buffer = Buffer.alloc(volumeSize);
    const file = fs.openSync(archivePath, 'r');
    try {
        for (let index = 0; ; index += 1) {
            const read = fs.readSync(file, buffer, 0, volumeSize, null);
            if (read === 0) {
                break;
            }
            const name = `${archiveName}.${String(index).padStart(2, '0')}`;
            fs.writeFileSync(path.join(volumesDir, name), buffer.subarray(0, read));
            names.push(name);
        }
    } finally {
        fs.closeSync(file);
    }
    if (names.length === 0) {
        fail('the release archive is empty');
    }

    const sumsFile = path.join(volumesDir, 'SHA256SUMS');
    const lines = names.map(
        (name) => `${sha256File(path.join(volumesDir, name))}  ${name}`,
    );
    fs.writeFileSync(sumsFile, `${lines.join('\n')}\n`);
    verifyChecksums(sumsFile);
    const combined = crypto.createHash('sha256');
    for (const name of names) {
        combined.update(fs.readFileSync(path.join(volumesDir, name)));
    }
    if (combined.digest('hex') !== archiveSha256) {
        fail('the combined volumes do not match the archive');
    }

    const copySources = names.join('+');
    const readme = [
        `tekit release archive ${archiveName}, split for Gitee`,
        '',
        `GitHub carries the whole ${archiveName}; these volumes are the same bytes.`,
        '',
        'Reassemble from the volumes in name order, in a POSIX shell:',
        '',
        `  cat ${archiveName}.?? > ${archiveName}`,
        '',
        'PowerShell (byte copy):',
        '',
        `  cmd /c copy /b ${copySources} ${archiveName}`,
        '',
        'Verify each volume with "sha256sum -c SHA256SUMS" (or Get-FileHash), then check the',
        'reassembled archive against this hash:',
        '',
        `  ${archiveSha256}`,
        '',
    ].join('\n');
    fs.writeFileSync(path.join(volumesDir, 'README.txt'), readme);
    return { names };
}

function readmeText({ versionName, versionCode, applicationId, apkSha256, certificateSha256 }) {
    return [
        `tekit ${versionName} (versionCode ${versionCode})`,
        `applicationId: ${applicationId}`,
        `APK SHA-256: ${apkSha256}`,
        `signing certificate SHA-256: ${certificateSha256}`,
        '',
        'This package is self-contained: Node.js 20 or newer and adb are the only host tools.',
        '',
        'Layout:',
        '  boot/                 pure-JS boot suite (installer, rewriter, config examples)',
        '  cert/iflytek.pem      combined PEM for the device and host rewriters',
        '  update/tekit.apk      signed release APK (embeds the same PEM for the device rewriter)',
        '  README.txt',
        '  SHA256SUMS            update/tekit.apk, cert/iflytek.pem and boot file hashes',
        '',
        'First install (Node.js >= 20 and adb in PATH):',
        '',
        '1. Copy boot/config.example/installer.json to boot/config/installer.json.',
        '2. Edit "appConfig" in that file. It is opaque: the installer passes it to the App',
        '   unchanged, and the App is the only validator.',
        '3. From the package root run:',
        '',
        '     node boot/installer/index.js',
        '',
        '   The default APK is update/tekit.apk under this package root. Use',
        '   --config <path> to read another installer config. On failure the installer',
        '   prints the failed phase, the error, the bootstrap helper output and a',
        '   filtered logcat tail to stderr; it writes no diagnostics directory or',
        '   files. On success it prints the serial, the installed version and the',
        '   daemon pid.',
        '',
        'Rewriter (a separate host process):',
        '',
        '1. Copy boot/config.example/rewriter.json to boot/config/rewriter.json.',
        '2. The example reads the shipped combined PEM at cert/iflytek.pem through the relative',
        '   path ../../cert/iflytek.pem. Point "cert" at another PEM only when replacing it. To',
        '   serve HTTP only, also set "privatePort": null; otherwise the private TLS listener',
        '   still needs the PEM.',
        '3. Run:',
        '',
        '     node boot/rewriter/index.js',
        '',
        'The rewriter reads boot/config/rewriter.json by default; --config <path> selects',
        'another file.',
        '',
        'The APK embeds the same PEM, so the device rewriter needs no certificate file on the',
        'device. No shell script is needed: every host command is node.',
        '',
        'SHA256SUMS lists update/tekit.apk, cert/iflytek.pem and every file under boot/ as',
        'paths relative to this directory, in the standard two-space "sha256  path" format.',
        '',
    ].join('\n');
}

function assemblePackage(candidateDir, skipBuild) {
    fs.mkdirSync(logDir, { recursive: true });

    if (!skipBuild) {
        console.log(`building signed release in ${projectRoot}`);
        const status = run('gradlew.bat :app:assembleRelease');
        if (status !== 0) {
            fail(`gradlew.bat :app:assembleRelease exited with ${status}`);
        }
    }

    if (!fs.existsSync(metadataFile)) {
        fail(
            `missing ${metadataFile}; ` +
                (skipBuild
                    ? '--skip-build needs an existing release build'
                    : 'the build produced no release metadata'),
        );
    }
    const metadata = JSON.parse(fs.readFileSync(metadataFile, 'utf8'));
    const element = metadata.elements?.[0];
    const versionCode = element?.versionCode;
    const versionName = element?.versionName;
    const applicationId = metadata.applicationId;
    const outputFile = element?.outputFile;
    if (!Number.isInteger(versionCode) || typeof versionName !== 'string' ||
        !applicationId || !outputFile) {
        fail(`cannot read versionCode, versionName or applicationId from ${metadataFile}`);
    }
    if (/[\\/:*?"<>|]/.test(versionName)) {
        fail(`versionName cannot be used in a file name: ${versionName}`);
    }
    const apkFile = path.join(releaseDir, outputFile);
    if (!fs.existsSync(apkFile)) {
        fail(`release APK is missing: ${apkFile}`);
    }

    if (!fs.existsSync(keystorePropertiesFile)) {
        fail(`missing ${keystorePropertiesFile}; release builds need the private signing key`);
    }
    const keystoreProperties = readProperties(keystorePropertiesFile);
    for (const key of ['storeFile', 'storePassword', 'keyAlias', 'keyPassword']) {
        if (!keystoreProperties.get(key)) {
            fail(`missing ${key} in ${keystorePropertiesFile}`);
        }
    }
    const storeFile = path.resolve(projectRoot, keystoreProperties.get('storeFile'));
    if (!fs.existsSync(storeFile)) {
        fail(`signing keystore is missing: ${storeFile}`);
    }

    const apksigner = findApksigner();
    console.log(`verifying ${apkFile} with build-tools ${buildToolsVersion} apksigner`);
    const verified = capture(
        `${quote(apksigner)} verify --print-certs --verbose ${quote(apkFile)}`,
        'apksigner',
    );
    if (verified.status !== 0) {
        fail(`apksigner verify failed with exit ${verified.status}`);
    }
    const signerCount = /Number of signers:\s*(\d+)/.exec(verified.output);
    if (!signerCount || Number(signerCount[1]) !== 1) {
        fail(`the release APK must have exactly one signer, found ${signerCount?.[1] ?? 'none'}`);
    }
    const reportedDigest = /certificate SHA-256 digest:\s*([0-9a-fA-F]+)/.exec(verified.output);
    if (!reportedDigest) {
        fail('apksigner did not report a signer certificate SHA-256 digest');
    }
    const certificateSha256 = reportedDigest[1].toLowerCase();

    // The APK must be signed by the key in develop/release/keystore.properties, not by any key that
    // happens to be present. keytool reads the expected certificate fingerprint.
    const keytool = path.join(javaHome, 'bin', 'keytool.exe');
    const expectedKey = capture(
        `${quote(keytool)} -list -v -keystore ${quote(storeFile)} ` +
            `-alias ${quote(keystoreProperties.get('keyAlias'))} ` +
            `-storepass ${quote(keystoreProperties.get('storePassword'))}`,
        'keytool',
    );
    if (expectedKey.status !== 0) {
        fail(`keytool cannot read ${storeFile} (exit ${expectedKey.status})`);
    }
    const expectedDigest = /SHA256:\s*([0-9A-Fa-f:]+)/.exec(expectedKey.output);
    if (!expectedDigest) {
        fail(`keytool did not report a SHA256 fingerprint for ${keystoreProperties.get('keyAlias')}`);
    }
    const expectedSha256 = expectedDigest[1].replace(/:/g, '').toLowerCase();
    if (expectedSha256 !== certificateSha256) {
        fail(
            `the APK is signed by ${certificateSha256}, not by ${expectedSha256} ` +
                `from ${keystorePropertiesFile}`,
        );
    }

    buildMocks();
    verifyApkEmbedsRewriterCertificate(apkFile);

    fs.rmSync(stagingDir, { recursive: true, force: true });
    fs.mkdirSync(packageRoot, { recursive: true });
    const stagedApk = path.join(packageRoot, 'update', 'tekit.apk');
    fs.mkdirSync(path.dirname(stagedApk), { recursive: true });
    fs.copyFileSync(apkFile, stagedApk);
    const apkSha256 = sha256File(stagedApk);
    if (apkSha256 !== sha256File(apkFile)) {
        fail('the staged APK does not match the built release APK');
    }

    stageBootSuite(versionName);
    stageRewriterCertificate();
    rewriteStagedCertPaths();
    verifyStagedRewriterConfig();
    verifyNoDevelopTmp(packageRoot);
    verifyInstallerDefaultApk(stagedApk);

    const innerChecksums = writePackageChecksums();
    const stagedReadme = path.join(packageRoot, 'README.txt');
    fs.writeFileSync(
        stagedReadme,
        readmeText({ versionName, versionCode, applicationId, apkSha256, certificateSha256 }),
    );

    const tar = findTar();
    const archiveName = `tekit-${versionName}-${versionCode}.tar.zst`;
    const archivePath = path.join(candidateDir, archiveName);
    packArchive(tar, archivePath);

    const requiredEntries = [
        `${packageName}/update/tekit.apk`,
        `${packageName}/cert/iflytek.pem`,
        `${packageName}/boot/installer/index.js`,
        `${packageName}/boot/rewriter/index.js`,
        `${packageName}/boot/config.example/installer.json`,
        `${packageName}/boot/config.example/rewriter.json`,
        `${packageName}/SHA256SUMS`,
    ];
    const entries = tarList(tar, archivePath);
    for (const required of requiredEntries) {
        if (!entries.includes(required)) {
            fail(`${archiveName} is missing ${required}`);
        }
    }
    const configExampleEntries = entries.filter((entry) => entry.includes('/config.example/'));
    const configExampleRoots = new Set(
        configExampleEntries.map((entry) => entry.slice(0, entry.indexOf('/config.example/'))),
    );
    if (configExampleRoots.size !== 1 || !configExampleRoots.has(`${packageName}/boot`)) {
        fail(`${archiveName} must have exactly one config.example, under boot/`);
    }
    if (entries.some((entry) => entry.startsWith(`${packageName}/config.example/`))) {
        fail(`${archiveName} contains the duplicate outer config.example`);
    }

    fs.rmSync(verifyDir, { recursive: true, force: true });
    fs.mkdirSync(verifyDir, { recursive: true });
    const unpacked = spawnSync(tar, ['-xf', archivePath, '-C', verifyDir], {
        stdio: 'inherit',
        env,
    });
    if (unpacked.error) {
        fail(`cannot extract ${archivePath}: ${unpacked.error.message}`);
    }
    if (unpacked.status !== 0) {
        fail(`${tar} -xf ${archivePath} exited with ${unpacked.status}`);
    }
    verifyChecksums(path.join(verifyDir, packageName, 'SHA256SUMS'));
    for (const required of requiredEntries.map((entry) => entry.slice(packageName.length + 1))) {
        if (!fs.existsSync(path.join(verifyDir, packageName, required))) {
            fail(`the extracted package is missing ${required}`);
        }
    }

    const archiveSha256 = sha256File(archivePath);
    const outerChecksumFile = path.join(candidateDir, 'SHA256SUMS');
    fs.writeFileSync(outerChecksumFile, `${archiveSha256}  ${archiveName}\n`);
    verifyChecksums(outerChecksumFile);
    const archiveSize = fs.statSync(archivePath).size;
    const volumes = writeVolumes(path.join(candidateDir, 'volumes'), archivePath, archiveName, archiveSha256);

    return {
        versionName, versionCode, applicationId, apkFile, apkSha256, certificateSha256,
        innerChecksums, archiveName, archiveSha256, archiveSize, volumes,
    };
}

function packageRelease({ outputDir = outDir, skipBuild = false } = {}) {
    javaHome = resolveJavaHome();
    env = {
        ...process.env,
        JAVA_HOME: javaHome,
        PATH: `${path.join(javaHome, 'bin')}${path.delimiter}${process.env.PATH ?? ''}`,
    };
    const {
        versionName, versionCode, applicationId, apkFile, apkSha256, certificateSha256,
        innerChecksums, archiveName, archiveSha256, archiveSize, volumes,
    } = buildPackageOutput(outputDir, (candidateDir) => assemblePackage(candidateDir, skipBuild), packageLock);

    console.log('');
    console.log(`release version: ${versionName} (versionCode ${versionCode})`);
    console.log(`applicationId: ${applicationId}`);
    console.log(`signed APK: ${apkFile}`);
    console.log(`APK SHA-256: ${apkSha256}`);
    console.log(`signing certificate SHA-256: ${certificateSha256}`);
    console.log(`package: ${packageRoot} (${innerChecksums.count} files in SHA256SUMS)`);
    console.log(`archive: ${path.join(outputDir, archiveName)}`);
    console.log(`archive SHA-256: ${archiveSha256}`);
    console.log(`archive size: ${archiveSize} bytes`);
    console.log(`checksums: ${path.join(outputDir, 'SHA256SUMS')}`);
    console.log(`volumes: ${volumes.names.join(', ')}`);
    console.log(`volume checksums: ${path.join(outputDir, 'volumes', 'SHA256SUMS')}`);
}

if (require.main === module) {
    try {
        packageRelease({ skipBuild: process.argv.includes('--skip-build') });
    } catch (error) {
        console.error(`release: ${error.message}`);
        process.exitCode = 1;
    }
}

module.exports = { packageRelease };
