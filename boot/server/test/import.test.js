'use strict';

// Imports of config.apps into the store. The analyzer is injected here; the
// real analyzer is exercised separately against generated ZIP files.

const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const { importApps } = require('../src/import');
const { Store } = require('../src/store');

const SIGNATURE = 'b'.repeat(32);
const SILENT = { log: () => {} };

async function withTempDir(fn) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-import-test-'));
    try {
        return await fn(dir);
    } finally {
        fs.rmSync(dir, { recursive: true, force: true });
    }
}

function writeApk(dir, name, bytes) {
    const filePath = path.join(dir, name);
    fs.writeFileSync(filePath, bytes);
    return filePath;
}

function analysisOf(bytes, overrides = {}) {
    return {
        versionCode: 3,
        versionName: '3.0',
        size: bytes.length,
        md5: crypto.createHash('md5').update(bytes).digest('hex'),
        signature: SIGNATURE,
        ...overrides,
    };
}

function entryOf(apk) {
    return { apk, package: 'app.tekit', appId: 1922656, name: 'tekit', rating: 5 };
}

test('imports a configured APK into the catalog and the apps directory', () =>
    withTempDir(async (dir) => {
        const bytes = Buffer.from('fake apk body');
        const analysis = analysisOf(bytes);
        const store = new Store(path.join(dir, 'data'));
        const apk = writeApk(dir, 'tekit.apk', bytes);

        importApps(store, [entryOf(apk)], { analyze: () => analysis, ...SILENT });

        assert.deepEqual(store.catalog(), {
            apps: [
                {
                    appId: 1922656,
                    name: 'tekit',
                    packageName: 'app.tekit',
                    versionCode: 3,
                    versionName: '3.0',
                    size: bytes.length,
                    rating: 5,
                    signature: SIGNATURE,
                    md5: analysis.md5,
                },
            ],
        });
        assert.deepEqual(fs.readFileSync(path.join(dir, 'data', 'apps', 'app.tekit', '3.apk')), bytes);
        assert.ok(fs.existsSync(path.join(dir, 'data', 'catalog.json')));
    }));

test('re-import is idempotent and a higher version becomes the catalog entry', () =>
    withTempDir(async (dir) => {
        const store = new Store(path.join(dir, 'data'));
        const version3 = Buffer.from('fake apk v3');
        const version4 = Buffer.from('fake apk v4, longer');
        const apk3 = writeApk(dir, 'tekit-3.apk', version3);
        const apk4 = writeApk(dir, 'tekit-4.apk', version4);
        const analysis3 = analysisOf(version3);
        const analysis4 = analysisOf(version4, { versionCode: 4, versionName: '4.0' });

        importApps(store, [entryOf(apk3)], { analyze: () => analysis3, ...SILENT });
        importApps(store, [entryOf(apk3)], { analyze: () => analysis3, ...SILENT });
        assert.equal(store.catalog().apps.length, 1);
        assert.equal(store.latest('app.tekit').versionCode, 3);

        importApps(store, [entryOf(apk4)], { analyze: () => analysis4, ...SILENT });
        assert.equal(store.latest('app.tekit').versionCode, 4);
        assert.ok(fs.existsSync(path.join(dir, 'data', 'apps', 'app.tekit', '3.apk')));
        assert.ok(fs.existsSync(path.join(dir, 'data', 'apps', 'app.tekit', '4.apk')));

        const reloaded = new Store(path.join(dir, 'data'));
        assert.deepEqual(reloaded.catalog(), store.catalog());
        assert.equal(reloaded.latest('app.tekit').md5, analysis4.md5);
    }));

test('rejects an APK without a signing certificate', () =>
    withTempDir(async (dir) => {
        const bytes = Buffer.from('fake apk body');
        const store = new Store(path.join(dir, 'data'));
        const apk = writeApk(dir, 'unsigned.apk', bytes);

        assert.throws(
            () => importApps(store, [entryOf(apk)], { analyze: () => analysisOf(bytes, { signature: null }), ...SILENT }),
            /cannot read the APK signing certificate; is the APK signed\?/,
        );
        assert.deepEqual(store.catalog(), { apps: [] });
    }));

test('rejects a missing APK and malformed analyzer metadata', () =>
    withTempDir(async (dir) => {
        const store = new Store(path.join(dir, 'data'));
        const missing = path.join(dir, 'missing.apk');

        assert.throws(() => importApps(store, [entryOf(missing)], { ...SILENT }), /cannot analyze .*missing\.apk/);

        const bytes = Buffer.from('fake apk body');
        const apk = writeApk(dir, 'tekit.apk', bytes);
        assert.throws(
            () => importApps(store, [entryOf(apk)], { analyze: () => analysisOf(bytes, { versionName: '' }), ...SILENT }),
            /invalid versionName/,
        );
        assert.throws(
            () => importApps(store, [entryOf(apk)], { analyze: () => analysisOf(bytes, { md5: 'not-hex' }), ...SILENT }),
            /invalid md5/,
        );
        assert.throws(
            () => importApps(store, [entryOf(apk)], { analyze: () => analysisOf(bytes, { size: 0 }), ...SILENT }),
            /invalid size/,
        );
    }));
