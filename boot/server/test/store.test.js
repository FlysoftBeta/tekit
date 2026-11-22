'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');

const { Store } = require('../src/store');
const { SIGNATURE, fakeAnalyzer, md5Hex, withTempDir, writePackage } = require('./support');

const METADATA = { appId: 1922656, name: 'tekit', rating: 5 };

function writeTekit(dataDir) {
    writePackage(dataDir, 'app.tekit', METADATA, [
        { file: '1.apk', bytes: Buffer.from('tekit v1') },
        { file: '2.apk', bytes: Buffer.from('tekit v2, longer') },
    ]);
}

test('creates the data layout, scans the catalog and writes catalog.json', () =>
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
        assert.ok(fs.statSync(path.join(dataDir, 'devices')).isDirectory());

        assert.deepEqual(JSON.parse(fs.readFileSync(path.join(dataDir, 'catalog.json'), 'utf8')), {
            packages: {
                'app.tekit': [
                    {
                        appId: 1922656,
                        name: 'tekit',
                        versionCode: 1,
                        versionName: '1.0',
                        size: Buffer.byteLength('tekit v1'),
                        rating: 5,
                        signature: SIGNATURE,
                        md5: md5Hex(Buffer.from('tekit v1')),
                    },
                    {
                        appId: 1922656,
                        name: 'tekit',
                        versionCode: 2,
                        versionName: '2.0',
                        size: version2Bytes.length,
                        rating: 5,
                        signature: SIGNATURE,
                        md5: md5Hex(version2Bytes),
                    },
                ],
            },
        });
    }));

test('an empty data directory has an empty catalog', () =>
    withTempDir((dir) => {
        const dataDir = path.join(dir, 'data');
        const store = new Store(dataDir, { analyze: fakeAnalyzer() });
        assert.deepEqual(store.catalog(), { apps: [] });
        assert.deepEqual(JSON.parse(fs.readFileSync(path.join(dataDir, 'catalog.json'), 'utf8')), {
            packages: {},
        });
    }));

test('registers devices idempotently and reloads them', () =>
    withTempDir((dir) => {
        const dataDir = path.join(dir, 'data');
        const store = new Store(dataDir, { analyze: fakeAnalyzer() });
        const params = { serial: 'SN-1', model: 'Test', manufacturer: 'TeKit', sdkInt: 34 };

        const first = store.register(params, 'http://server.test');
        assert.deepEqual(first, { serial: 'SN-1', token: first.token, serverUrl: 'http://server.test' });
        assert.match(first.token, /^[0-9a-f]{48}$/);

        const again = store.register({ ...params, model: 'Ignored' }, 'http://server.test');
        assert.deepEqual(again, first);

        const stored = JSON.parse(fs.readFileSync(path.join(dataDir, 'devices', 'SN-1.json'), 'utf8'));
        assert.deepEqual(stored, {
            info: { serial: 'SN-1', model: 'Test', manufacturer: 'TeKit', sdkInt: 34 },
            token: first.token,
        });

        const reloaded = new Store(dataDir, { analyze: fakeAnalyzer() });
        assert.equal(reloaded.deviceByToken(first.token).info.model, 'Test');
        assert.equal(reloaded.deviceByToken('nope'), undefined);
    }));

test('rejects malformed device files', () =>
    withTempDir((dir) => {
        const dataDir = path.join(dir, 'data');
        new Store(dataDir, { analyze: fakeAnalyzer() });
        const devicePath = path.join(dataDir, 'devices', 'SN-1.json');
        const device = {
            info: { serial: 'SN-1', model: 'Test', manufacturer: 'TeKit', sdkInt: 34 },
            token: 'a'.repeat(48),
        };

        const cases = [
            [{ ...device, config: null }, /unknown field "config"/],
            [{ info: device.info }, /missing field "token"/],
            [{ ...device, info: { ...device.info, serial: '../evil' } }, /invalid serial/],
            [{ ...device, info: { ...device.info, sdkInt: -1 } }, /field "sdkInt" must be >= 0/],
        ];
        for (const [value, pattern] of cases) {
            fs.writeFileSync(devicePath, JSON.stringify(value));
            assert.throws(() => new Store(dataDir, { analyze: fakeAnalyzer() }), pattern);
        }

        fs.writeFileSync(devicePath, '{"info":');
        assert.throws(() => new Store(dataDir, { analyze: fakeAnalyzer() }), /invalid .*SN-1\.json: /);
    }));

test('rejects a device file whose name does not match its serial', () =>
    withTempDir((dir) => {
        const dataDir = path.join(dir, 'data');
        new Store(dataDir, { analyze: fakeAnalyzer() });
        fs.writeFileSync(
            path.join(dataDir, 'devices', 'other.json'),
            JSON.stringify({
                info: { serial: 'SN-1', model: '', manufacturer: '', sdkInt: 34 },
                token: 'b'.repeat(48),
            }),
        );
        assert.throws(() => new Store(dataDir, { analyze: fakeAnalyzer() }), /device serial is SN-1/);
    }));
