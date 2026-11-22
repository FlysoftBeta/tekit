'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');

const { Store } = require('../src/store');
const { SIGNATURE, fakeAnalyzer, md5Hex, withTempDir, writePackage } = require('./support');

function writeTekit(dataDir) {
    writePackage(dataDir, 'app.tekit', undefined, [
        { file: '1.apk', bytes: Buffer.from('tekit v1') },
        { file: '2.apk', bytes: Buffer.from('tekit v2, longer') },
    ]);
}

test('scans the app item into memory and exposes its highest version', () =>
    withTempDir((dir) => {
        const dataDir = path.join(dir, 'data');
        writeTekit(dataDir);

        const store = new Store(dataDir, { analyze: fakeAnalyzer() });

        const version2Bytes = Buffer.from('tekit v2, longer');
        assert.deepEqual(store.catalog(), {
            apps: [
                {
                    appId: 1922656,
                    name: 'tekit',
                    packageName: 'app.tekit',
                    versionCode: 2,
                    versionName: '2.0',
                    size: version2Bytes.length,
                    rating: 5,
                    signature: SIGNATURE,
                    md5: md5Hex(version2Bytes),
                },
            ],
        });
        assert.equal(store.latest('app.tekit').file, path.join(dataDir, 'apps', 'app.tekit', '2.apk'));
        assert.equal(store.latest('app.missing'), undefined);
        assert.equal(fs.existsSync(path.join(dataDir, 'catalog.json')), false);
        assert.equal(fs.existsSync(path.join(dataDir, 'devices')), false);
    }));

test('an empty data directory has an empty catalog', () =>
    withTempDir((dir) => {
        const store = new Store(path.join(dir, 'data'), { analyze: fakeAnalyzer() });
        assert.deepEqual(store.catalog(), { apps: [] });
    }));

test('registers devices in memory only', () =>
    withTempDir((dir) => {
        const dataDir = path.join(dir, 'data');
        const store = new Store(dataDir, { analyze: fakeAnalyzer() });
        const params = { serial: 'SN-1', model: 'Test', manufacturer: 'TeKit', sdkInt: 34 };

        const first = store.register(params, 'http://server.test');
        assert.deepEqual(first, { serial: 'SN-1', token: first.token, serverUrl: 'http://server.test' });
        assert.match(first.token, /^[0-9a-f]{48}$/);

        const again = store.register({ ...params, model: 'Ignored' }, 'http://server.test');
        assert.deepEqual(again, first);
        assert.equal(store.deviceByToken(first.token).info.model, 'Test');
        assert.equal(store.deviceByToken('nope'), undefined);
        assert.equal(fs.existsSync(path.join(dataDir, 'devices')), false);
    }));
