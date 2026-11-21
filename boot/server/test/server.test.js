'use strict';

// End-to-end HTTP tests against a real server on an ephemeral port.

const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const { createServer } = require('../src/server');
const { Store } = require('../src/store');

const ADMIN_TOKEN = 'test-admin-token';
const SIGNATURE = '0123456789abcdef0123456789abcdef';
const PEM = '-----BEGIN CERTIFICATE-----\ncert\n-----END CERTIFICATE-----\n';

function makeConfig(dataDir) {
    return {
        listen: { host: '127.0.0.1', port: 0 },
        publicUrl: 'http://tekit.test',
        adminToken: ADMIN_TOKEN,
        selfPackage: 'app.tekit',
        download: { scheme: 'https', host: 'api.changyan.com', pathPrefix: '/tekit/apk/' },
        vpnPackages: ['com.iflytek.mdmstore', 'com.iflytek.mdmservice'],
        mitm: { certs: [{ hostPattern: '*.changyan.com', pem: PEM }] },
        dataDir,
        apps: [],
    };
}

function overrideConfig() {
    return {
        serverUrl: 'http://override.test:9000',
        token: 'override-token',
        selfPackage: 'app.tekit.override',
        download: { scheme: 'http', host: 'download.test', pathPrefix: '/apk/' },
        mitm: { certs: [{ hostPattern: '*.test', pem: 'PEM' }] },
        vpnPackages: ['com.example.a', 'com.example.b'],
    };
}

function md5Hex(bytes) {
    return crypto.createHash('md5').update(bytes).digest('hex');
}

async function startServer() {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-server-test-'));
    const config = makeConfig(dir);
    const store = new Store(dir);
    const server = createServer({ config, store });
    await new Promise((resolve, reject) => {
        server.once('error', reject);
        server.listen(0, '127.0.0.1', resolve);
    });
    return {
        config,
        store,
        dir,
        port: server.address().port,
        async close() {
            await new Promise((resolve) => server.close(resolve));
            fs.rmSync(dir, { recursive: true, force: true });
        },
    };
}

async function withServer(fn) {
    const context = await startServer();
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
                    const responseBody = Buffer.concat(chunks);
                    resolve({ status: res.statusCode, headers: res.headers, body: responseBody });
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

function uploadApk(context, packageName, versionCode, versionName, bytes, options = {}) {
    const appId = options.appId ?? 1001;
    const name = options.name ?? 'App';
    const rating = options.rating ?? 4;
    const token = options.token ?? ADMIN_TOKEN;
    const query =
        `appId=${appId}&name=${encodeURIComponent(name)}&rating=${rating}` + `&signature=${SIGNATURE}`;
    const requestPath =
        `/api/v1/admin/apps/${encodeURIComponent(packageName)}/${versionCode}/` +
        `${encodeURIComponent(versionName)}?${query}`;
    return requestJson(context, 'PUT', requestPath, {
        body: bytes,
        token,
        contentType: 'application/vnd.android.package-archive',
    });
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
        assert.equal(first.serial, 'SN-1');
        assert.equal(first.serverUrl, context.config.publicUrl);
        assert.match(first.token, /^[0-9a-f]{48}$/);

        const second = await register(context, 'SN-1', { model: 'Ignored' });
        assert.deepEqual(second, first);

        const deviceFile = path.join(context.dir, 'devices', 'SN-1.json');
        assert.ok(fs.existsSync(deviceFile));
        const reloaded = new Store(context.dir);
        assert.equal(reloaded.deviceByToken(first.token).info.model, 'Test');
    }));

test('register rejects malformed and non-strict JSON bodies', () =>
    withServer(async (context) => {
        const cases = [
            ['unknown field', { serial: 'SN-1', model: 'M', manufacturer: 'X', sdkInt: 34, extra: true }, /unknown field "extra"/],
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
    withServer(async (context) => {
        const device = await register(context, 'SN-1');

        const missing = await requestJson(context, 'GET', '/api/v1/devices/SN-1/bootstrap', { token: device.token });
        assert.equal(missing.status, 404);
        assert.equal(missing.json.error, 'NOT_FOUND');

        const apk = Buffer.from('tekit apk bytes');
        const upload = await uploadApk(context, 'app.tekit', 12, '1.2', apk, { appId: 42, name: 'tekit', rating: 3 });
        assert.equal(upload.status, 200, upload.text);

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
        assert.equal(config.serverUrl, context.config.publicUrl);
        assert.equal(config.token, device.token);
        assert.equal(config.selfPackage, 'app.tekit');
        assert.deepEqual(config.download, context.config.download);
        assert.deepEqual(config.mitm, { certs: [{ hostPattern: '*.changyan.com', pem: PEM }] });
        assert.deepEqual(config.vpnPackages, context.config.vpnPackages);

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
        assert.equal(selfApp.appId, 42);
        assert.equal(selfApp.name, 'tekit');
        assert.equal(selfApp.packageName, 'app.tekit');
        assert.equal(selfApp.versionCode, 12);
        assert.equal(selfApp.versionName, '1.2');
        assert.equal(selfApp.size, apk.length);
        assert.equal(selfApp.rating, 3);
        assert.equal(selfApp.signature, SIGNATURE);
        assert.equal(selfApp.md5, md5Hex(apk));
        assert.equal(selfApp.downloadUrl, `https://api.changyan.com/tekit/apk/${md5Hex(apk)}.apk`);

        const configResponse = await requestJson(context, 'GET', '/api/v1/devices/SN-1/config', { token: device.token });
        assert.equal(configResponse.status, 200);
        assert.deepEqual(configResponse.json, config);
    }));

test('admin device config override wins over the defaults and is persisted', () =>
    withServer(async (context) => {
        const device = await register(context, 'SN-1');
        const other = await register(context, 'SN-2');

        const defaults = await requestJson(context, 'GET', '/api/v1/devices/SN-1/config', { token: device.token });
        assert.equal(defaults.status, 200);
        assert.equal(defaults.json.serverUrl, context.config.publicUrl);
        assert.equal(defaults.json.token, device.token);
        assert.equal(defaults.json.selfPackage, 'app.tekit');

        const override = overrideConfig();
        const put = await requestJson(context, 'PUT', '/api/v1/admin/devices/SN-1/config', {
            token: ADMIN_TOKEN,
            body: Buffer.from(JSON.stringify(override), 'utf8'),
        });
        assert.equal(put.status, 200, put.text);
        assert.deepEqual(put.json, override);

        const stored = await requestJson(context, 'GET', '/api/v1/devices/SN-1/config', { token: device.token });
        assert.deepEqual(stored.json, override);

        const otherStored = await requestJson(context, 'GET', '/api/v1/devices/SN-2/config', { token: other.token });
        assert.equal(otherStored.json.serverUrl, context.config.publicUrl);
        assert.equal(otherStored.json.token, other.token);

        const devices = await requestJson(context, 'GET', '/api/v1/admin/devices', { token: ADMIN_TOKEN });
        assert.equal(devices.status, 200);
        assert.deepEqual(
            devices.json.map((entry) => entry.serial),
            ['SN-1', 'SN-2'],
        );
        assert.deepEqual(devices.json[0].config, override);
        assert.equal(devices.json[1].config, null);
        assert.equal(devices.json[0].token, device.token);
        assert.equal(devices.json[0].model, 'Test');
        assert.equal(devices.json[0].sdkInt, 34);

        assert.deepEqual(new Store(context.dir).device('SN-1').config, override);

        const unknown = await requestJson(context, 'PUT', '/api/v1/admin/devices/UNKNOWN/config', {
            token: ADMIN_TOKEN,
            body: Buffer.from(JSON.stringify(override), 'utf8'),
        });
        assert.equal(unknown.status, 404);

        const withExtra = { ...override, extra: 1 };
        const rejected = await requestJson(context, 'PUT', '/api/v1/admin/devices/SN-1/config', {
            token: ADMIN_TOKEN,
            body: Buffer.from(JSON.stringify(withExtra), 'utf8'),
        });
        assert.equal(rejected.status, 400);
        assert.match(rejected.json.message, /unknown field "extra"/);
    }));

test('catalog and APK download serve the highest uploaded version byte for byte', () =>
    withServer(async (context) => {
        const device = await register(context, 'SN-1');
        const first = Buffer.from('first apk body');
        const second = Buffer.from('second apk body, longer than the first');

        const uploadFirst = await uploadApk(context, 'com.example.tool', 1, '1.0', first, {
            appId: 7,
            name: 'Tool One',
        });
        assert.equal(uploadFirst.status, 200, uploadFirst.text);
        assert.equal(uploadFirst.json.packageName, 'com.example.tool');
        assert.equal(uploadFirst.json.appId, 7);
        assert.equal(uploadFirst.json.name, 'Tool One');
        assert.equal(uploadFirst.json.versionCode, 1);
        assert.equal(uploadFirst.json.versionName, '1.0');
        assert.equal(uploadFirst.json.size, first.length);
        assert.equal(uploadFirst.json.md5, md5Hex(first));
        assert.equal(uploadFirst.json.rating, 4);
        assert.equal(uploadFirst.json.signature, SIGNATURE);

        const uploadSecond = await uploadApk(context, 'com.example.tool', 2, '2.0', second, {
            appId: 7,
            name: 'Tool Two',
        });
        assert.equal(uploadSecond.status, 200, uploadSecond.text);

        const catalog = await requestJson(context, 'GET', '/api/v1/catalog', { token: device.token });
        assert.equal(catalog.status, 200);
        assert.equal(catalog.json.apps.length, 1);
        assert.equal(catalog.json.apps[0].versionCode, 2);
        assert.equal(catalog.json.apps[0].versionName, '2.0');
        assert.equal(catalog.json.apps[0].md5, md5Hex(second));

        const adminCatalog = await requestJson(context, 'GET', '/api/v1/admin/apps', { token: ADMIN_TOKEN });
        assert.deepEqual(adminCatalog.json, catalog.json);

        const download = await request(context, 'GET', '/api/v1/catalog/com.example.tool/apk', {
            token: device.token,
        });
        assert.equal(download.status, 200);
        assert.equal(download.headers['content-type'], 'application/vnd.android.package-archive');
        assert.equal(Number(download.headers['content-length']), second.length);
        assert.deepEqual(download.body, second);

        const missingPackage = await requestJson(context, 'GET', '/api/v1/catalog/com.example.missing/apk', {
            token: device.token,
        });
        assert.equal(missingPackage.status, 404);

        const noToken = await requestJson(context, 'GET', '/api/v1/catalog');
        assert.equal(noToken.status, 401);

        const adminTokenIsNotADeviceToken = await requestJson(context, 'GET', '/api/v1/catalog', { token: ADMIN_TOKEN });
        assert.equal(adminTokenIsNotADeviceToken.status, 401);
    }));

test('APK upload requires the admin token and all metadata query parameters', () =>
    withServer(async (context) => {
        const apk = Buffer.from('apk bytes');
        const noToken = await requestJson(
            context,
            'PUT',
            `/api/v1/admin/apps/com.example.tool/1/1.0?appId=1&name=Tool&rating=4&signature=${SIGNATURE}`,
            { body: apk },
        );
        assert.equal(noToken.status, 401);
        assert.equal(noToken.json.error, 'UNAUTHORIZED');

        const base = '/api/v1/admin/apps/com.example.tool/1/1.0';
        const missingQuery = await requestJson(context, 'PUT', base, { body: apk, token: ADMIN_TOKEN });
        assert.equal(missingQuery.status, 400);
        assert.match(missingQuery.json.message, /missing query parameter appId/);

        const badSignature = await requestJson(
            context,
            'PUT',
            `${base}?appId=1&name=Tool&rating=4&signature=not-hex`,
            { body: apk, token: ADMIN_TOKEN },
        );
        assert.equal(badSignature.status, 400);
        assert.match(badSignature.json.message, /signature must be the hex MD5/);

        const emptyBody = await requestJson(
            context,
            'PUT',
            `${base}?appId=1&name=Tool&rating=4&signature=${SIGNATURE}`,
            { body: Buffer.alloc(0), token: ADMIN_TOKEN },
        );
        assert.equal(emptyBody.status, 400);
        assert.match(emptyBody.json.message, /APK body is empty/);

        const missingName = await requestJson(
            context,
            'PUT',
            `${base}?appId=1&rating=4&signature=${SIGNATURE}`,
            { body: apk, token: ADMIN_TOKEN },
        );
        assert.equal(missingName.status, 400);

        const badVersionCode = await requestJson(
            context,
            'PUT',
            `/api/v1/admin/apps/com.example.tool/abc/1.0?appId=1&name=Tool&rating=4&signature=${SIGNATURE}`,
            { body: apk, token: ADMIN_TOKEN },
        );
        assert.equal(badVersionCode.status, 400);
    }));

test('admin endpoints require the admin token', () =>
    withServer(async (context) => {
        assert.equal((await requestJson(context, 'GET', '/api/v1/admin/apps')).status, 401);
        assert.equal((await requestJson(context, 'GET', '/api/v1/admin/apps', { token: 'wrong' })).status, 401);
        assert.equal((await requestJson(context, 'GET', '/api/v1/admin/devices', { token: 'wrong' })).status, 401);
        assert.equal((await requestJson(context, 'DELETE', '/api/v1/admin/apps/com.example.tool')).status, 401);
        assert.equal((await requestJson(context, 'PUT', '/api/v1/admin/devices/SN-1/config')).status, 401);

        const accepted = await requestJson(context, 'GET', '/api/v1/admin/apps', { token: ADMIN_TOKEN });
        assert.equal(accepted.status, 200);
        assert.deepEqual(accepted.json, { apps: [] });
    }));

test('admin deletes remove packages and devices', () =>
    withServer(async (context) => {
        const device = await register(context, 'SN-1');
        await uploadApk(context, 'com.example.tool', 1, '1.0', Buffer.from('apk'));

        const deleteApp = await request(context, 'DELETE', '/api/v1/admin/apps/com.example.tool', {
            token: ADMIN_TOKEN,
        });
        assert.equal(deleteApp.status, 204);

        const catalog = await requestJson(context, 'GET', '/api/v1/catalog', { token: device.token });
        assert.deepEqual(catalog.json, { apps: [] });
        assert.ok(!fs.existsSync(path.join(context.dir, 'apps', 'com.example.tool')));
        assert.equal(
            (await requestJson(context, 'GET', '/api/v1/catalog/com.example.tool/apk', { token: device.token })).status,
            404,
        );
        assert.equal(
            (await requestJson(context, 'DELETE', '/api/v1/admin/apps/com.example.tool', { token: ADMIN_TOKEN })).status,
            404,
        );

        const deleteDevice = await request(context, 'DELETE', '/api/v1/admin/devices/SN-1', { token: ADMIN_TOKEN });
        assert.equal(deleteDevice.status, 204);
        assert.equal(
            (await requestJson(context, 'GET', '/api/v1/devices/SN-1/config', { token: device.token })).status,
            401,
        );
        assert.ok(!fs.existsSync(path.join(context.dir, 'devices', 'SN-1.json')));
        assert.equal(
            (await requestJson(context, 'DELETE', '/api/v1/admin/devices/SN-1', { token: ADMIN_TOKEN })).status,
            404,
        );
    }));

test('unknown paths, methods and unsafe segments answer with JSON errors', () =>
    withServer(async (context) => {
        const cases = [
            ['GET', '/api/v2/health', 404, 'NOT_FOUND'],
            ['GET', '/public', 404, 'NOT_FOUND'],
            ['GET', '/api/v1/devices', 404, 'NOT_FOUND'],
            ['POST', '/api/v1/health', 404, 'NOT_FOUND'],
            ['DELETE', '/api/v1/health', 404, 'NOT_FOUND'],
        ];
        for (const [method, requestPath, status, code] of cases) {
            const response = await requestJson(context, method, requestPath);
            assert.equal(response.status, status, `${method} ${requestPath}`);
            assert.equal(response.json.error, code, `${method} ${requestPath}`);
            assert.equal(typeof response.json.message, 'string');
        }

        const device = await register(context, 'SN-1');
        const traversal = await requestJson(context, 'GET', '/api/v1/devices/..%2Fsecret/bootstrap', {
            token: device.token,
        });
        assert.equal(traversal.status, 400);
        assert.match(traversal.json.message, /invalid serial/);

        const badEncoding = await requestJson(context, 'GET', '/api/v1/catalog/%zz/apk', { token: device.token });
        assert.equal(badEncoding.status, 400);
        assert.match(badEncoding.json.message, /invalid path encoding/);
    }));
