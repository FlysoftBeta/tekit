'use strict';

const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const {
    activationScript,
    apiUrl,
    bootstrapConfig,
    bootstrapScript,
    md5File,
    verifyApk,
} = require('../src/pipeline');

function tempDir(t) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-installer-test-'));
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
    return dir;
}

test('server paths keep an optional deployment prefix', () => {
    assert.equal(
        apiUrl('http://127.0.0.1:8080', '/api/v1/devices'),
        'http://127.0.0.1:8080/api/v1/devices',
    );
    assert.equal(
        apiUrl('https://example.test/tekit/', '/api/v1/devices'),
        'https://example.test/tekit/api/v1/devices',
    );
});

test('bootstrap config wraps the server payload as version 1', () => {
    const payload = {
        config: { serverUrl: 'http://server' },
        selfApp: { md5: 'abc' },
        bootNetwork: { targets: [] },
    };
    assert.deepEqual(bootstrapConfig(payload), {
        version: 1,
        config: { serverUrl: 'http://server' },
        selfApp: { md5: 'abc' },
    });
    assert.deepEqual(Object.keys(bootstrapConfig(payload)), ['version', 'config', 'selfApp']);
});

test('bootstrap and activation scripts start eng with the expected class', () => {
    assert.match(bootstrapScript(), /app\.tekit\.daemon\.eng\.EngMain/);
    assert.match(bootstrapScript(), /\/data\/local\/tmp\/tekit\.apk/);
    assert.match(activationScript('app.tekit'), /pm path app\.tekit/);
    assert.match(activationScript('app.tekit'), /--nice-name=tekit-eng/);
});

test('md5File hashes the staged APK', async (t) => {
    const directory = tempDir(t);
    const file = path.join(directory, 'a.apk');
    fs.writeFileSync(file, 'apk');
    const expected = crypto.createHash('md5').update('apk').digest('hex');
    assert.equal(await md5File(file), expected);
});

test('verifyApk accepts matching md5 and size', async (t) => {
    const directory = tempDir(t);
    const file = path.join(directory, 'a.apk');
    fs.writeFileSync(file, 'apk');
    const md5 = crypto.createHash('md5').update('apk').digest('hex');
    const result = await verifyApk(file, { md5, size: 3 });
    assert.deepEqual(result, { md5, size: 3 });
});

test('verifyApk rejects a wrong md5 and size', async (t) => {
    const directory = tempDir(t);
    const file = path.join(directory, 'a.apk');
    fs.writeFileSync(file, 'apk');
    const md5 = crypto.createHash('md5').update('apk').digest('hex');
    await assert.rejects(() => verifyApk(file, { md5: 'nope', size: 3 }), /MD5 不匹配/);
    await assert.rejects(() => verifyApk(file, { md5, size: 4 }), /大小不匹配/);
});
