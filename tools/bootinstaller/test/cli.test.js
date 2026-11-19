'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const { apiUrl, bootstrapConfig, bootstrapScript, md5File } = require('../lib/cli');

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

test('bootstrap config wraps the server payload with the device APK path', () => {
    const payload = {
        config: { serverUrl: 'http://server' },
        selfApp: { md5: 'abc' },
        bootNetwork: { serverHost: 'api.example' },
    };
    assert.deepEqual(bootstrapConfig(payload), {
        version: 1,
        config: { serverUrl: 'http://server' },
        selfApp: { md5: 'abc' },
        bootNetwork: { apkPath: '/data/local/tmp/tekit.apk', spec: { serverHost: 'api.example' } },
    });
    assert.match(bootstrapScript(), /app\.tekit\.daemon\.eng\.EngMain/);
    assert.match(bootstrapScript(), /\/data\/local\/tmp\/tekit\.apk/);
});

test('md5File hashes the staged APK', async () => {
    const directory = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-test-'));
    const file = path.join(directory, 'a.apk');
    fs.writeFileSync(file, 'apk');
    const expected = require('node:crypto').createHash('md5').update('apk').digest('hex');
    assert.equal(await md5File(file), expected);
    fs.rmSync(directory, { recursive: true, force: true });
});
