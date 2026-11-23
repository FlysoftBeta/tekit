'use strict';

const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const {
    BOOTSTRAP_TIMEOUT_SEC,
    ENGINEER_ACTIVITY,
    activationScript,
    apiUrl,
    apkCachePath,
    bootstrapConfig,
    bootstrapScript,
    cachedApk,
    downloadApk,
    md5File,
    verifyApk,
} = require('../src/pipeline');

function tempDir(t) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-installer-test-'));
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
    return dir;
}

/** Starts a loopback HTTP server and returns its base URL. */
async function startServer(t, handler) {
    const server = http.createServer({ keepAlive: false }, handler);
    t.after(() => new Promise((resolve) => server.close(resolve)));
    await new Promise((resolve, reject) => {
        server.once('error', reject);
        server.listen(0, '127.0.0.1', resolve);
    });
    return `http://127.0.0.1:${server.address().port}`;
}

function md5(buffer) {
    return crypto.createHash('md5').update(buffer).digest('hex');
}

test('the engineering mode activity and bootstrap timeout are fixed', () => {
    assert.equal(ENGINEER_ACTIVITY, 'com.sprd.engineermode/.EngineerModeActivity');
    assert.equal(BOOTSTRAP_TIMEOUT_SEC, 1800);
});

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

test('bootstrap config wraps the payload and points the MDM record at the loopback APK server', () => {
    const md5Value = 'a'.repeat(32);
    const payload = {
        config: { selfPackage: 'app.tekit', token: 'device-token' },
        selfApp: {
            appId: 1,
            name: 'tekit',
            packageName: 'app.tekit',
            downloadUrl: 'https://api.changyan.com/tekit/apk/a.apk',
            versionCode: 1,
            versionName: '0.1',
            size: 3,
            rating: 5,
            signature: 'b'.repeat(32),
            md5: md5Value,
        },
    };
    const config = bootstrapConfig(payload, 'http://device.example:8080');
    assert.deepEqual(Object.keys(config), ['version', 'config', 'selfApp']);
    assert.equal(config.version, 1);
    assert.deepEqual(config.config, {
        ...payload.config,
        serverUrl: 'http://device.example:8080',
    });
    assert.deepEqual(config.selfApp, {
        ...payload.selfApp,
        downloadUrl: `http://127.0.0.1:18080/${md5Value}.apk`,
    });
    assert.equal(payload.selfApp.downloadUrl, 'https://api.changyan.com/tekit/apk/a.apk');
    assert.throws(() => bootstrapConfig(payload), /publicUrl/);
});

test('bootstrap and activation scripts start eng with the expected class', () => {
    assert.match(bootstrapScript(), /app\.tekit\.daemon\.eng\.EngMain/);
    assert.match(bootstrapScript(), /\/data\/local\/tmp\/tekit\/tekit\.apk/);
    assert.match(activationScript('app.tekit'), /pm path app\.tekit/);
    assert.match(activationScript('app.tekit'), /--nice-name=tekit-eng/);
});

test('downloadApk fetches the self package from the catalog with the device token', async (t) => {
    const apk = Buffer.from('apk bytes');
    const seen = {};
    const base = await startServer(t, (req, res) => {
        seen.method = req.method;
        seen.url = req.url;
        seen.authorization = req.headers.authorization;
        res.writeHead(200, { 'Content-Type': 'application/vnd.android.package-archive' });
        res.end(apk);
    });
    const destination = path.join(tempDir(t), 'downloaded.apk');
    const url = await downloadApk(base, 'device-token', 'app.tekit', destination);
    assert.equal(url, `${base}/api/v1/catalog/app.tekit/apk`);
    assert.equal(seen.method, 'GET');
    assert.equal(seen.url, '/api/v1/catalog/app.tekit/apk');
    assert.equal(seen.authorization, 'Bearer device-token');
    assert.deepEqual(fs.readFileSync(destination), apk);
    assert.deepEqual(await verifyApk(destination, { md5: md5(apk), size: apk.length }), {
        md5: md5(apk),
        size: apk.length,
    });
});

test('downloadApk reports a server failure without writing the destination', async (t) => {
    const base = await startServer(t, (req, res) => {
        res.writeHead(404, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: 'NOT_FOUND', message: 'package app.tekit is not in the catalog' }));
    });
    const destination = path.join(tempDir(t), 'missing.apk');
    await assert.rejects(
        () => downloadApk(base, 'device-token', 'app.tekit', destination),
        /server 请求失败（HTTP 404）/,
    );
    assert.equal(fs.existsSync(destination), false);
});

test('md5File hashes the downloaded APK', async (t) => {
    const directory = tempDir(t);
    const file = path.join(directory, 'a.apk');
    fs.writeFileSync(file, 'apk');
    assert.equal(await md5File(file), md5(Buffer.from('apk')));
});

test('verifyApk accepts matching md5 and size', async (t) => {
    const directory = tempDir(t);
    const file = path.join(directory, 'a.apk');
    fs.writeFileSync(file, 'apk');
    const digest = md5(Buffer.from('apk'));
    assert.deepEqual(await verifyApk(file, { md5: digest, size: 3 }), { md5: digest, size: 3 });
});

test('verifyApk rejects a wrong md5 and size', async (t) => {
    const directory = tempDir(t);
    const file = path.join(directory, 'a.apk');
    fs.writeFileSync(file, 'apk');
    const digest = md5(Buffer.from('apk'));
    await assert.rejects(() => verifyApk(file, { md5: 'nope', size: 3 }), /MD5 不匹配/);
    await assert.rejects(() => verifyApk(file, { md5: digest, size: 4 }), /大小不匹配/);
});

test('cachedApk accepts a matching cache and rejects corrupt entries', async (t) => {
    const directory = tempDir(t);
    const bytes = Buffer.from('cached apk');
    const digest = md5(bytes);
    const expected = { md5: digest, size: bytes.length };
    const file = apkCachePath(directory, digest);
    fs.writeFileSync(file, bytes);
    assert.equal(await cachedApk(directory, expected), file);

    fs.writeFileSync(file, 'tampered');
    assert.equal(await cachedApk(directory, expected), null);

    fs.rmSync(file);
    assert.equal(await cachedApk(directory, expected), null);
});
