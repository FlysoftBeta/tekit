'use strict';

// End-to-end HTTP tests against a real server on an ephemeral port.

const assert = require('node:assert/strict');
const fs = require('node:fs');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const { CERT_PEM, DOWNLOAD, MITM, SELF_PACKAGE, VPN_PACKAGES } = require('../src/constants');
const { createServer } = require('../src/server');
const { Store } = require('../src/store');
const { SIGNATURE, fakeAnalyzer, md5Hex, writePackage } = require('./support');

const PUBLIC_URL = 'http://tekit.test';

const SELF_APP = {
    packageName: 'app.tekit',
    metadata: { appId: 1922656, name: 'tekit', rating: 5 },
    versions: [{ file: '1.apk', bytes: Buffer.from('tekit apk bytes') }],
};

const SELF_APP_V2 = Buffer.from('second apk body, longer than the first');

function multiVersionSelfApp() {
    return {
        packageName: 'app.tekit',
        metadata: { appId: 1922656, name: 'tekit', rating: 5 },
        versions: [
            { file: '1.apk', bytes: Buffer.from('first apk body') },
            { file: '2.apk', bytes: SELF_APP_V2 },
        ],
    };
}

function toolApp() {
    return {
        packageName: 'com.example.tool',
        metadata: { appId: 7, name: 'Tool', rating: 4 },
        versions: [{ file: '10.apk', bytes: Buffer.from('tool apk') }],
    };
}

function makeConfig() {
    return { listen: { host: '127.0.0.1', port: 0 }, publicUrl: PUBLIC_URL };
}

async function startServer({ packages = [] } = {}) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-server-test-'));
    const dataDir = path.join(dir, 'data');
    for (const entry of packages) {
        writePackage(dataDir, entry.packageName, entry.metadata, entry.versions);
    }
    const config = makeConfig();
    const store = new Store(dataDir, { analyze: fakeAnalyzer() });
    const server = createServer({ config, store });
    await new Promise((resolve, reject) => {
        server.once('error', reject);
        server.listen(0, '127.0.0.1', resolve);
    });
    return {
        config,
        store,
        dir,
        dataDir,
        port: server.address().port,
        async close() {
            await new Promise((resolve) => server.close(resolve));
            fs.rmSync(dir, { recursive: true, force: true });
        },
    };
}

async function withServer(options, fn) {
    if (typeof options === 'function') {
        fn = options;
        options = {};
    }
    const context = await startServer(options);
    try {
        return await fn(context);
    } finally {
        await context.close();
    }
}

function request(context, method, requestPath, { body, token, contentType } = {}) {
    return new Promise((resolve, reject) => {
        const headers = {};
        if (body !== undefined) {
            headers['Content-Type'] = contentType ?? 'application/json';
            headers['Content-Length'] = String(body.length);
        }
        if (token !== undefined) headers.Authorization = `Bearer ${token}`;
        const req = http.request(
            { host: '127.0.0.1', port: context.port, method, path: requestPath, headers, agent: false },
            (res) => {
                const chunks = [];
                res.on('data', (chunk) => chunks.push(chunk));
                res.on('end', () => {
                    resolve({ status: res.statusCode, headers: res.headers, body: Buffer.concat(chunks) });
                });
            },
        );
        req.on('error', reject);
        if (body !== undefined) req.write(body);
        req.end();
    });
}

async function requestJson(context, method, requestPath, options = {}) {
    const response = await request(context, method, requestPath, options);
    const text = response.body.toString('utf8');
    return {
        status: response.status,
        headers: response.headers,
        body: response.body,
        text,
        json: text === '' ? undefined : JSON.parse(text),
    };
}

async function register(context, serial, overrides = {}) {
    const body = { serial, model: 'Test', manufacturer: 'TeKit', sdkInt: 34, ...overrides };
    const response = await requestJson(context, 'POST', '/api/v1/devices', {
        body: Buffer.from(JSON.stringify(body), 'utf8'),
    });
    assert.equal(response.status, 200, response.text);
    return response.json;
}

test('health is public and returns the wire version exactly', () =>
    withServer(async (context) => {
        const response = await requestJson(context, 'GET', '/api/v1/health');
        assert.equal(response.status, 200);
        assert.equal(response.text, '{"version":1}');
        assert.match(response.headers['content-type'], /^application\/json; charset=utf-8$/);
    }));

test('register is idempotent per serial and persisted', () =>
    withServer(async (context) => {
        const first = await register(context, 'SN-1');
        assert.deepEqual(Object.keys(first).sort(), ['serial', 'serverUrl', 'token']);
        assert.equal(first.serial, 'SN-1');
        assert.equal(first.serverUrl, PUBLIC_URL);
        assert.match(first.token, /^[0-9a-f]{48}$/);

        const second = await register(context, 'SN-1', { model: 'Ignored' });
        assert.deepEqual(second, first);

        const deviceFile = path.join(context.dataDir, 'devices', 'SN-1.json');
        const stored = JSON.parse(fs.readFileSync(deviceFile, 'utf8'));
        assert.deepEqual(Object.keys(stored).sort(), ['info', 'token']);
        assert.deepEqual(stored.info, { serial: 'SN-1', model: 'Test', manufacturer: 'TeKit', sdkInt: 34 });

        const reloaded = new Store(context.dataDir, { analyze: fakeAnalyzer() });
        assert.equal(reloaded.deviceByToken(first.token).info.model, 'Test');
    }));

test('register rejects malformed and non-strict JSON bodies', () =>
    withServer(async (context) => {
        const cases = [
            [
                'unknown field',
                { serial: 'SN-1', model: 'M', manufacturer: 'X', sdkInt: 34, extra: true },
                /unknown field "extra"/,
            ],
            ['missing field', { serial: 'SN-1', model: 'M', manufacturer: 'X' }, /missing field "sdkInt"/],
            ['wrong sdkInt type', { serial: 'SN-1', model: 'M', manufacturer: 'X', sdkInt: '34' }, /must be an integer/],
            ['negative sdkInt', { serial: 'SN-1', model: 'M', manufacturer: 'X', sdkInt: -1 }, /must be >= 0/],
            ['unsafe serial', { serial: '../SN-1', model: 'M', manufacturer: 'X', sdkInt: 34 }, /invalid serial/],
        ];
        for (const [label, body, pattern] of cases) {
            const response = await requestJson(context, 'POST', '/api/v1/devices', {
                body: Buffer.from(JSON.stringify(body), 'utf8'),
            });
            assert.equal(response.status, 400, label);
            assert.equal(response.json.error, 'BAD_REQUEST', label);
            assert.match(response.json.message, pattern, label);
        }

        const empty = await requestJson(context, 'POST', '/api/v1/devices', { body: Buffer.alloc(0) });
        assert.equal(empty.status, 400);
        assert.match(empty.json.message, /request body is empty/);

        const malformed = await requestJson(context, 'POST', '/api/v1/devices', {
            body: Buffer.from('{"serial":', 'utf8'),
        });
        assert.equal(malformed.status, 400);
        assert.match(malformed.json.message, /invalid JSON/);
    }));

test('device endpoints only accept the token of that device', () =>
    withServer(async (context) => {
        const device = await register(context, 'SN-1');
        const other = await register(context, 'SN-2');

        const noToken = await requestJson(context, 'GET', '/api/v1/devices/SN-1/bootstrap');
        assert.equal(noToken.status, 401);
        assert.equal(noToken.json.error, 'UNAUTHORIZED');

        const wrongToken = await requestJson(context, 'GET', '/api/v1/devices/SN-1/config', { token: 'not-a-token' });
        assert.equal(wrongToken.status, 401);

        const noCatalogToken = await requestJson(context, 'GET', '/api/v1/catalog');
        assert.equal(noCatalogToken.status, 401);

        const forbidden = await requestJson(context, 'GET', '/api/v1/devices/SN-2/bootstrap', { token: device.token });
        assert.equal(forbidden.status, 403);
        assert.equal(forbidden.json.error, 'FORBIDDEN');

        const forbiddenConfig = await requestJson(context, 'GET', '/api/v1/devices/SN-1/config', { token: other.token });
        assert.equal(forbiddenConfig.status, 403);
    }));

test('bootstrap returns the device config and the self app without bootNetwork', () =>
    withServer({ packages: [multiVersionSelfApp()] }, async (context) => {
        const device = await register(context, 'SN-1');

        const response = await requestJson(context, 'GET', '/api/v1/devices/SN-1/bootstrap', { token: device.token });
        assert.equal(response.status, 200);
        const payload = response.json;
        assert.deepEqual(Object.keys(payload).sort(), ['config', 'selfApp']);
        assert.equal(payload.bootNetwork, undefined);

        const config = payload.config;
        assert.deepEqual(Object.keys(config).sort(), [
            'download',
            'mitm',
            'selfPackage',
            'serverUrl',
            'token',
            'vpnPackages',
        ]);
        assert.deepEqual(config, {
            serverUrl: PUBLIC_URL,
            token: device.token,
            selfPackage: 'app.tekit',
            download: DOWNLOAD,
            mitm: MITM,
            vpnPackages: VPN_PACKAGES,
        });
        assert.equal(config.mitm.certs[0].pem, CERT_PEM);

        const selfApp = payload.selfApp;
        assert.deepEqual(Object.keys(selfApp).sort(), [
            'appId',
            'downloadUrl',
            'md5',
            'name',
            'packageName',
            'rating',
            'signature',
            'size',
            'versionCode',
            'versionName',
        ]);
        assert.equal(selfApp.appId, 1922656);
        assert.equal(selfApp.name, 'tekit');
        assert.equal(selfApp.packageName, SELF_PACKAGE);
        assert.equal(selfApp.versionCode, 2);
        assert.equal(selfApp.versionName, '2.0');
        assert.equal(selfApp.size, SELF_APP_V2.length);
        assert.equal(selfApp.rating, 5);
        assert.equal(selfApp.signature, SIGNATURE);
        assert.equal(selfApp.md5, md5Hex(SELF_APP_V2));
        assert.equal(selfApp.downloadUrl, `http://127.0.0.1:18080/${md5Hex(SELF_APP_V2)}.apk`);

        const configResponse = await requestJson(context, 'GET', '/api/v1/devices/SN-1/config', { token: device.token });
        assert.equal(configResponse.status, 200);
        assert.deepEqual(configResponse.json, config);
    }));

test('bootstrap fails when the self package is not in the catalog', () =>
    withServer({ packages: [toolApp()] }, async (context) => {
        const device = await register(context, 'SN-1');
        const response = await requestJson(context, 'GET', '/api/v1/devices/SN-1/bootstrap', { token: device.token });
        assert.equal(response.status, 404);
        assert.equal(response.json.error, 'NOT_FOUND');
        assert.match(response.json.message, /package app\.tekit is not in the catalog/);

        const config = await requestJson(context, 'GET', '/api/v1/devices/SN-1/config', { token: device.token });
        assert.equal(config.status, 200);
    }));

test('catalog requires a device token and lists the highest version of every package', () =>
    withServer({ packages: [multiVersionSelfApp(), toolApp()] }, async (context) => {
        const device = await register(context, 'SN-1');

        const noToken = await requestJson(context, 'GET', '/api/v1/catalog');
        assert.equal(noToken.status, 401);

        const response = await requestJson(context, 'GET', '/api/v1/catalog', { token: device.token });
        assert.equal(response.status, 200);
        assert.deepEqual(response.json, {
            apps: [
                {
                    appId: 1922656,
                    name: 'tekit',
                    packageName: 'app.tekit',
                    versionCode: 2,
                    versionName: '2.0',
                    size: SELF_APP_V2.length,
                    rating: 5,
                    signature: SIGNATURE,
                    md5: md5Hex(SELF_APP_V2),
                },
                {
                    appId: 7,
                    name: 'Tool',
                    packageName: 'com.example.tool',
                    versionCode: 10,
                    versionName: '10.0',
                    size: Buffer.byteLength('tool apk'),
                    rating: 4,
                    signature: SIGNATURE,
                    md5: md5Hex(Buffer.from('tool apk')),
                },
            ],
        });
    }));

test('catalog APK serves the highest version byte for byte', () =>
    withServer({ packages: [multiVersionSelfApp()] }, async (context) => {
        const device = await register(context, 'SN-1');

        const download = await request(context, 'GET', '/api/v1/catalog/app.tekit/apk', { token: device.token });
        assert.equal(download.status, 200);
        assert.equal(download.headers['content-type'], 'application/vnd.android.package-archive');
        assert.equal(Number(download.headers['content-length']), SELF_APP_V2.length);
        assert.deepEqual(download.body, SELF_APP_V2);

        const noToken = await requestJson(context, 'GET', '/api/v1/catalog/app.tekit/apk');
        assert.equal(noToken.status, 401);

        const missingPackage = await requestJson(context, 'GET', '/api/v1/catalog/app.missing/apk', {
            token: device.token,
        });
        assert.equal(missingPackage.status, 404);
        assert.equal(missingPackage.json.error, 'NOT_FOUND');

        const traversal = await requestJson(context, 'GET', '/api/v1/catalog/..%2Fsecret/apk', { token: device.token });
        assert.equal(traversal.status, 400);
        assert.match(traversal.json.message, /invalid package name/);

        const badEncoding = await requestJson(context, 'GET', '/api/v1/catalog/%zz/apk', { token: device.token });
        assert.equal(badEncoding.status, 400);
        assert.match(badEncoding.json.message, /invalid path encoding/);
    }));

test('the admin API does not exist', () =>
    withServer(async (context) => {
        const cases = [
            ['GET', '/api/v1/admin/apps'],
            ['PUT', '/api/v1/admin/apps/app.tekit/1/1.0'],
            ['DELETE', '/api/v1/admin/apps/app.tekit'],
            ['GET', '/api/v1/admin/devices'],
            ['PUT', '/api/v1/admin/devices/SN-1/config'],
            ['DELETE', '/api/v1/admin/devices/SN-1'],
        ];
        for (const [method, requestPath] of cases) {
            const response = await requestJson(context, method, requestPath, { token: 'anything' });
            assert.equal(response.status, 404, `${method} ${requestPath}`);
            assert.equal(response.json.error, 'NOT_FOUND', `${method} ${requestPath}`);
        }
    }));

test('unknown paths, methods and unsafe segments answer with JSON errors', () =>
    withServer(async (context) => {
        const cases = [
            ['GET', '/api/v2/health'],
            ['GET', '/public'],
            ['GET', '/api/v1/devices'],
            ['POST', '/api/v1/health'],
            ['DELETE', '/api/v1/health'],
            ['PUT', '/api/v1/catalog/app.tekit/apk'],
        ];
        for (const [method, requestPath] of cases) {
            const response = await requestJson(context, method, requestPath);
            assert.equal(response.status, 404, `${method} ${requestPath}`);
            assert.equal(response.json.error, 'NOT_FOUND', `${method} ${requestPath}`);
            assert.equal(typeof response.json.message, 'string');
        }

        const device = await register(context, 'SN-1');
        const traversal = await requestJson(context, 'GET', '/api/v1/devices/..%2Fsecret/bootstrap', {
            token: device.token,
        });
        assert.equal(traversal.status, 400);
        assert.match(traversal.json.message, /invalid serial/);
    }));
