#!/usr/bin/env node
'use strict';

// Builds the signed ng release, verifies it with the SDK's apksigner and packs a self-contained
// install zip under develop/release/out/ng. It never uploads and holds no credentials: the signing
// key and its passwords stay in the gitignored develop/release/keystore.properties.

const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');

const ngRoot = path.join(__dirname, '..', '..');
const repoRoot = path.join(ngRoot, '..');
const releaseDir = path.join(ngRoot, 'app', 'build', 'outputs', 'apk', 'release');
const metadataFile = path.join(releaseDir, 'output-metadata.json');
const keystorePropertiesFile = path.join(repoRoot, 'develop', 'release', 'keystore.properties');
const outDir = path.join(repoRoot, 'develop', 'release', 'out', 'ng');
const installScript = path.join(ngRoot, 'bootstrap', 'install.sh');
const logDir = path.join(ngRoot, 'build', 'release-logs');
const stagingDir = path.join(ngRoot, 'build', 'release-package');
const buildToolsVersion = '37.0.0';
const skipBuild = process.argv.includes('--skip-build');

function fail(message) {
    console.error(`release: ${message}`);
    process.exit(1);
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

const javaHome = resolveJavaHome();
const env = {
    ...process.env,
    JAVA_HOME: javaHome,
    PATH: `${path.join(javaHome, 'bin')}${path.delimiter}${process.env.PATH ?? ''}`,
};

/** Runs a command through the shell with inherited stdio; returns its exit status. */
function run(commandLine, cwd = ngRoot) {
    const result = spawnSync(commandLine, { cwd, stdio: 'inherit', shell: true, env });
    if (result.error) {
        fail(`cannot run ${commandLine}: ${result.error.message}`);
    }
    return result.status;
}

/** Runs a command with stdout/stderr redirected to a log file, prints it and returns both. */
function capture(commandLine, label, cwd = ngRoot) {
    const logFile = path.join(logDir, `${label}.log`);
    const status = run(`${commandLine} > ${quote(logFile)} 2>&1`, cwd);
    const output = fs.existsSync(logFile) ? fs.readFileSync(logFile, 'utf8') : '';
    process.stdout.write(output);
    return { status, output };
}

function readLocalSdkDir() {
    const file = path.join(ngRoot, 'local.properties');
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
            'ANDROID_HOME/ANDROID_SDK_ROOT, fix ng/local.properties or install the SDK. Tried: ' +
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

fs.mkdirSync(logDir, { recursive: true });

if (!skipBuild) {
    console.log(`building signed release in ${ngRoot}`);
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
const storeFile = path.resolve(ngRoot, keystoreProperties.get('storeFile'));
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

fs.mkdirSync(outDir, { recursive: true });
const apkName = 'tekit.apk';
const versionedName = `tekit-${versionName}-${versionCode}.apk`;
const apkPath = path.join(outDir, apkName);
const versionedApkPath = path.join(outDir, versionedName);
fs.copyFileSync(apkFile, apkPath);
fs.copyFileSync(apkFile, versionedApkPath);
const apkSha256 = sha256File(apkPath);
const checksumFile = path.join(outDir, 'SHA256SUMS');
fs.writeFileSync(
    checksumFile,
    `${apkSha256}  ${apkName}\n${apkSha256}  ${versionedName}\n`,
);
verifyChecksums(checksumFile);

fs.rmSync(stagingDir, { recursive: true, force: true });
fs.mkdirSync(stagingDir, { recursive: true });
fs.copyFileSync(apkPath, path.join(stagingDir, apkName));
fs.copyFileSync(installScript, path.join(stagingDir, 'install.sh'));
const stagedChecksums = path.join(stagingDir, 'SHA256SUMS');
fs.writeFileSync(stagedChecksums, `${apkSha256}  ${apkName}\n`);
verifyChecksums(stagedChecksums);

const readme = [
    `tekit ng ${versionName} (versionCode ${versionCode})`,
    `applicationId: ${applicationId}`,
    `APK SHA-256: ${apkSha256}`,
    `signing certificate SHA-256: ${certificateSha256}`,
    '',
    'Install on a connected device with adb and bash:',
    '',
    '  bash install.sh tekit.apk',
    '',
    'SHA256SUMS covers tekit.apk (sha256sum -c SHA256SUMS).',
    '',
].join('\n');
fs.writeFileSync(path.join(stagingDir, 'README.txt'), readme);

const zipPath = path.join(outDir, `tekit-${versionName}-${versionCode}.zip`);
fs.rmSync(zipPath, { force: true });
const tar = path.join(process.env.SystemRoot ?? 'C:\\Windows', 'System32', 'tar.exe');
if (!fs.existsSync(tar)) {
    fail(`Windows tar is missing: ${tar}`);
}
const packed = spawnSync(
    tar,
    ['-a', '-c', '-f', zipPath, '-C', stagingDir, apkName, 'SHA256SUMS', 'install.sh', 'README.txt'],
    { cwd: ngRoot, stdio: 'inherit', env },
);
if (packed.error) {
    fail(`cannot run ${tar}: ${packed.error.message}`);
}
if (packed.status !== 0) {
    fail(`${tar} exited with ${packed.status}`);
}
const listed = capture(`${quote(tar)} -tf ${quote(zipPath)}`, 'zip-list');
if (listed.status !== 0) {
    fail(`cannot list ${zipPath} (exit ${listed.status})`);
}
const entries = listed.output.split(/\r?\n/).filter((entry) => entry.trim() !== '');
for (const required of [apkName, 'SHA256SUMS', 'install.sh', 'README.txt']) {
    if (!entries.includes(required)) {
        fail(`zip is missing ${required}`);
    }
}

console.log('');
console.log(`release version: ${versionName} (versionCode ${versionCode})`);
console.log(`applicationId: ${applicationId}`);
console.log(`signed APK: ${apkPath}`);
console.log(`versioned APK: ${versionedApkPath}`);
console.log(`APK SHA-256: ${apkSha256}`);
console.log(`signing certificate SHA-256: ${certificateSha256}`);
console.log(`checksums: ${checksumFile}`);
console.log(`install zip: ${zipPath}`);
console.log('not uploaded: uploading is a separate, explicit step');
