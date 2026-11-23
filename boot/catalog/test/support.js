'use strict';

// Helpers shared by the tests. No production code here.

const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const SIGNATURE = 'a'.repeat(32);

function md5Hex(bytes) {
    return crypto.createHash('md5').update(bytes).digest('hex');
}

async function withTempDir(fn) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-server-test-'));
    try {
        return await fn(dir);
    } finally {
        fs.rmSync(dir, { recursive: true, force: true });
    }
}

/** Writes `<dataDir>/apps/<package>/metadata.json` plus the given APK files. */
function writePackage(dataDir, packageName, metadata, versions) {
    const packageDir = path.join(dataDir, 'apps', packageName);
    fs.mkdirSync(packageDir, { recursive: true });
    if (metadata !== undefined) {
        fs.writeFileSync(path.join(packageDir, 'metadata.json'), `${JSON.stringify(metadata)}\n`);
    }
    for (const version of versions) {
        fs.writeFileSync(path.join(packageDir, version.file), version.bytes);
    }
    return packageDir;
}

/** Analyzer stub: the versionCode is the leading number of the APK file name. */
function fakeAnalyzer(overrides = {}) {
    return (apkPath) => {
        const bytes = fs.readFileSync(apkPath);
        const versionCode = Number(/^(\d+)/.exec(path.basename(apkPath))?.[1]);
        return {
            versionCode,
            versionName: `${versionCode}.0`,
            size: bytes.length,
            md5: md5Hex(bytes),
            signature: SIGNATURE,
            ...overrides,
        };
    };
}

module.exports = { SIGNATURE, fakeAnalyzer, md5Hex, withTempDir, writePackage };
