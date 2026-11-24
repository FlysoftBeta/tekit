'use strict';

// Scans `<data>/server/apps`: every directory there is a package; the
// directory name is the package name, metadata.json carries what the APK
// cannot (appId/name/rating) and every *.apk file is a version. The APK files
// are the source of truth for versionCode/versionName/size/md5/signature. The
// analyzer is injectable so tests do not need real signed APKs.

const fs = require('node:fs');
const path = require('node:path');

const { analyzeApk } = require('./apk');
const { SELF_APP, SELF_PACKAGE } = require('./constants');
const { ValidationError, expectObject, expectKeys, stringField, integerField } = require('./wire');

const METADATA_FILE = 'metadata.json';
const METADATA_FIELDS = ['appId', 'name', 'rating'];
const APK_SUFFIX = '.apk';
const MD5_HEX = /^[0-9a-f]{32}$/;

/**
 * Returns Map<packageName, Map<versionCode, app>> for [appsDir]. An app is
 * `{appId, name, rating, versionCode, versionName, size, signature, md5, file}`
 * where `file` is the absolute path of that version's APK.
 */
function scanApps(appsDir, { analyze = analyzeApk } = {}) {
    const packages = new Map();
    for (const entry of fs.readdirSync(appsDir, { withFileTypes: true })) {
        if (entry.name.startsWith('.')) continue;
        const packageDir = path.join(appsDir, entry.name);
        if (!entry.isDirectory()) throw new Error(`invalid ${packageDir}: not a package directory`);
        packages.set(entry.name, scanPackage(entry.name, packageDir, analyze));
    }
    return packages;
}

function scanPackage(packageName, packageDir, analyze) {
    const metadata = readMetadata(path.join(packageDir, METADATA_FILE), packageName);
    const apkFiles = fs
        .readdirSync(packageDir, { withFileTypes: true })
        .filter((entry) => entry.isFile() && !entry.name.startsWith('.') && entry.name.endsWith(APK_SUFFIX))
        .map((entry) => path.join(packageDir, entry.name))
        .sort();
    if (apkFiles.length === 0) throw new Error(`invalid ${packageDir}: no *${APK_SUFFIX} file`);

    const versions = new Map();
    for (const apkPath of apkFiles) {
        const analysis = analyzeApkFile(apkPath, analyze);
        if (versions.has(analysis.versionCode)) {
            throw new Error(
                `invalid ${apkPath}: duplicate versionCode ${analysis.versionCode} in package ${packageName}`,
            );
        }
        const name = metadata.name ?? analysis.label ?? packageName;
        const { label: ignoredLabel, ...analysisFields } = analysis;
        void ignoredLabel;
        versions.set(analysis.versionCode, { ...metadata, ...analysisFields, name, file: apkPath });
    }
    return versions;
}

function readMetadata(metadataPath, packageName) {
    let text;
    try {
        text = fs.readFileSync(metadataPath, 'utf8');
    } catch (error) {
        if (error.code === 'ENOENT') {
            // The app item is loaded from the APK; self metadata is compiled in,
            // other packages get a stable in-memory default.
            return packageName === SELF_PACKAGE
                ? { ...SELF_APP }
                : { appId: 0, name: null, rating: 5 };
        }
        throw new Error(`invalid ${metadataPath}: cannot read: ${error.message}`);
    }
    let raw;
    try {
        raw = JSON.parse(text);
    } catch (error) {
        throw new Error(`invalid ${metadataPath}: ${error.message}`);
    }
    try {
        const object = expectObject(raw, 'metadata');
        expectKeys(object, METADATA_FIELDS, 'metadata');
        return {
            appId: integerField(object, 'appId', 'metadata', { min: 0 }),
            name: stringField(object, 'name', 'metadata'),
            rating: integerField(object, 'rating', 'metadata', { min: 0 }),
        };
    } catch (error) {
        if (error instanceof ValidationError) throw new Error(`invalid ${metadataPath}: ${error.message}`);
        throw error;
    }
}

function analyzeApkFile(apkPath, analyze) {
    let analysis;
    try {
        analysis = analyze(apkPath);
    } catch (error) {
        throw new Error(`cannot analyze ${apkPath}: ${error.message}`);
    }
    if (!Number.isSafeInteger(analysis.versionCode) || analysis.versionCode < 0) {
        throw new Error(`invalid ${apkPath}: invalid versionCode`);
    }
    if (typeof analysis.versionName !== 'string' || analysis.versionName === '') {
        throw new Error(`invalid ${apkPath}: invalid versionName`);
    }
    if (!Number.isSafeInteger(analysis.size) || analysis.size <= 0) {
        throw new Error(`invalid ${apkPath}: invalid size`);
    }
    if (typeof analysis.md5 !== 'string' || !MD5_HEX.test(analysis.md5)) {
        throw new Error(`invalid ${apkPath}: invalid md5`);
    }
    if (typeof analysis.signature !== 'string' || !MD5_HEX.test(analysis.signature)) {
        throw new Error(`invalid ${apkPath}: cannot read the APK signing certificate; is the APK signed?`);
    }
    return {
        versionCode: analysis.versionCode,
        label: analysis.label ?? null,
        versionName: analysis.versionName,
        size: analysis.size,
        md5: analysis.md5,
        signature: analysis.signature,
    };
}

module.exports = { scanApps };
