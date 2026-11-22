'use strict';

// The scanner is tested against generated package directories; a real signed
// APK is not committed as a test artifact, so the analyzer is injected.

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');

const { scanApps } = require('../src/scan');
const { SIGNATURE, fakeAnalyzer, md5Hex, withTempDir, writePackage } = require('./support');

const METADATA = { appId: 1922656, name: 'tekit', rating: 5 };

function appsDirOf(dir) {
    return path.join(dir, 'data', 'apps');
}

test('scans every package, its metadata and every APK version', () =>
    withTempDir((dir) => {
        const appsDir = appsDirOf(dir);
        const tekitDir = writePackage(path.join(dir, 'data'), 'app.tekit', METADATA, [
            { file: '1.apk', bytes: Buffer.from('tekit v1') },
            { file: '2.apk', bytes: Buffer.from('tekit v2, longer') },
        ]);
        writePackage(path.join(dir, 'data'), 'com.example.tool', { appId: 7, name: 'Tool', rating: 3 }, [
            { file: '10.apk', bytes: Buffer.from('tool') },
        ]);

        const packages = scanApps(appsDir, { analyze: fakeAnalyzer() });

        assert.deepEqual([...packages.keys()], ['app.tekit', 'com.example.tool']);
        const tekit = packages.get('app.tekit');
        assert.deepEqual([...tekit.keys()], [1, 2]);
        assert.deepEqual(tekit.get(2), {
            appId: 1922656,
            name: 'tekit',
            rating: 5,
            versionCode: 2,
            versionName: '2.0',
            size: Buffer.byteLength('tekit v2, longer'),
            md5: md5Hex(Buffer.from('tekit v2, longer')),
            signature: SIGNATURE,
            file: path.join(tekitDir, '2.apk'),
        });
        assert.equal(packages.get('com.example.tool').get(10).appId, 7);
    }));

test('ignores hidden entries and non-APK files', () =>
    withTempDir((dir) => {
        const appsDir = appsDirOf(dir);
        fs.mkdirSync(path.join(appsDir, '.cache'), { recursive: true });
        fs.writeFileSync(path.join(appsDir, '.cache', 'junk'), 'x');
        const packageDir = writePackage(path.join(dir, 'data'), 'app.tekit', METADATA, [
            { file: '1.apk', bytes: Buffer.from('tekit') },
        ]);
        fs.writeFileSync(path.join(packageDir, '.1.apk.tmp'), 'partial');
        fs.writeFileSync(path.join(packageDir, 'notes.txt'), 'not an apk');

        const packages = scanApps(appsDir, { analyze: fakeAnalyzer() });
        assert.deepEqual([...packages.keys()], ['app.tekit']);
        assert.deepEqual([...packages.get('app.tekit').keys()], [1]);
    }));

test('loads app.tekit without metadata.json using compiled defaults', () =>
    withTempDir((dir) => {
        const appsDir = appsDirOf(dir);
        writePackage(path.join(dir, 'data'), 'app.tekit', undefined, [
            { file: '1.apk', bytes: Buffer.from('tekit') },
        ]);
        const packages = scanApps(appsDir, { analyze: fakeAnalyzer() });
        const app = packages.get('app.tekit').get(1);
        assert.equal(app.appId, 1922656);
        assert.equal(app.name, 'tekit');
        assert.equal(app.rating, 5);
    }));

test('rejects a package without APK files', () =>
    withTempDir((dir) => {
        writePackage(path.join(dir, 'data'), 'app.tekit', METADATA, []);
        assert.throws(
            () => scanApps(appsDirOf(dir), { analyze: fakeAnalyzer() }),
            /invalid .*app\.tekit: no \*\.apk file/,
        );
    }));

test('rejects invalid metadata', () =>
    withTempDir((dir) => {
        const appsDir = appsDirOf(dir);
        const packageDir = writePackage(path.join(dir, 'data'), 'app.tekit', METADATA, [
            { file: '1.apk', bytes: Buffer.from('tekit') },
        ]);
        const cases = [
            [{ appId: 1, name: 'tekit', rating: 5, extra: true }, /metadata: unknown field "extra"/],
            [{ appId: 1, name: 'tekit' }, /metadata: missing field "rating"/],
            [{ appId: -1, name: 'tekit', rating: 5 }, /field "appId" must be >= 0/],
            [{ appId: 1, name: '', rating: 5 }, /field "name" must not be empty/],
            [{ appId: '1', name: 'tekit', rating: 5 }, /field "appId" must be an integer/],
            [[], /metadata: must be a JSON object/],
        ];
        for (const [metadata, pattern] of cases) {
            fs.writeFileSync(path.join(packageDir, 'metadata.json'), JSON.stringify(metadata));
            assert.throws(() => scanApps(appsDir, { analyze: fakeAnalyzer() }), pattern);
        }
        fs.writeFileSync(path.join(packageDir, 'metadata.json'), '{"appId":');
        assert.throws(() => scanApps(appsDir, { analyze: fakeAnalyzer() }), /invalid .*metadata\.json: /);
    }));

test('rejects malformed APK analysis', () =>
    withTempDir((dir) => {
        const appsDir = appsDirOf(dir);
        writePackage(path.join(dir, 'data'), 'app.tekit', METADATA, [
            { file: '1.apk', bytes: Buffer.from('tekit') },
        ]);
        const cases = [
            [{ versionCode: -1 }, /invalid .*1\.apk: invalid versionCode/],
            [{ versionName: '' }, /invalid .*1\.apk: invalid versionName/],
            [{ size: 0 }, /invalid .*1\.apk: invalid size/],
            [{ md5: 'not-hex' }, /invalid .*1\.apk: invalid md5/],
            [{ signature: null }, /invalid .*1\.apk: cannot read the APK signing certificate; is the APK signed\?/],
        ];
        for (const [overrides, pattern] of cases) {
            assert.throws(() => scanApps(appsDir, { analyze: fakeAnalyzer(overrides) }), pattern);
        }
    }));

test('rejects a duplicate versionCode in one package', () =>
    withTempDir((dir) => {
        writePackage(path.join(dir, 'data'), 'app.tekit', METADATA, [
            { file: '1.apk', bytes: Buffer.from('a') },
            { file: '01.apk', bytes: Buffer.from('b') },
        ]);
        assert.throws(
            () => scanApps(appsDirOf(dir), { analyze: fakeAnalyzer() }),
            /duplicate versionCode 1 in package app\.tekit/,
        );
    }));

test('rejects non-package entries and analyzer failures', () =>
    withTempDir((dir) => {
        const appsDir = appsDirOf(dir);
        fs.mkdirSync(appsDir, { recursive: true });
        fs.writeFileSync(path.join(appsDir, 'stray.txt'), 'x');
        assert.throws(() => scanApps(appsDir, { analyze: fakeAnalyzer() }), /not a package directory/);
        fs.rmSync(path.join(appsDir, 'stray.txt'));

        writePackage(path.join(dir, 'data'), 'app.tekit', METADATA, [
            { file: '1.apk', bytes: Buffer.from('tekit') },
        ]);
        const failing = () => {
            throw new Error('boom');
        };
        assert.throws(() => scanApps(appsDir, { analyze: failing }), /cannot analyze .*1\.apk: boom/);
    }));
