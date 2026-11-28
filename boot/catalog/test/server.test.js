'use strict';

// End-to-end HTTP tests against a real server on an ephemeral port.

const assert = require('node:assert/strict');
const fs = require('node:fs');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const { createServer } = require('../src/server');
const { Store } = require('../src/store');
const { SIGNATURE, fakeAnalyzer, md5Hex, writePackage } = require('./support');

const PUBLIC_URL = 'http://tekit.test';


const SELF_APP_V2 = Buffer.from('second apk body, longer than the first');

function multiVersionSelfApp() {
    return {
        packageName: 'app.tekit',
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

function request(context, method, requestPath) {
    return new Promise((resolve, reject) => {
        const req = http.request(
            { host: '127.0.0.1', port: context.port, method, path: requestPath, agent: false },
            (res) => {
                const chunks = [];
                res.on('data', (chunk) => chunks.push(chunk));
                res.on('end', () => {
                    resolve({ status: res.statusCode, headers: res.headers, body: Buffer.concat(chunks) });
                });
            },
        );
        req.on('error', reject);
        req.end();
    });
}

async function requestJson(context, method, requestPath) {
    const response = await request(context, method, requestPath);
    const text = response.body.toString('utf8');
    return {
        status: response.status,
        headers: response.headers,
        body: response.body,
        text,
        json: text === '' ? undefined : JSON.parse(text),
    };
}

test('health is public and returns the wire version exactly', () =>
    withServer(async (context) => {
        const response = await requestJson(context, 'GET', '/api/v1/health');
        assert.equal(response.status, 200);
        assert.equal(response.text, '{"version":1}');
        assert.match(response.headers['content-type'], /^application\/json; charset=utf-8$/);
    }));

test('the manifest lists the highest version of every package with its public APK URL', () =>
    withServer({ packages: [multiVersionSelfApp(), toolApp()] }, async (context) => {
        const response = await requestJson(context, 'GET', '/api/v1/manifest');
        assert.equal(response.status, 200);
        assert.deepEqual(response.json, {
            name: 'tekit catalog',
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
                    iconUrl: null,
                    apkUrl: `${PUBLIC_URL}/api/v1/catalog/app.tekit/apk`,
                    source: 'catalog',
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
                    iconUrl: null,
                    apkUrl: `${PUBLIC_URL}/api/v1/catalog/com.example.tool/apk`,
                    source: 'catalog',
                },
            ],
        });
    }));

test('catalog APK serves the highest version byte for byte', () =>
    withServer({ packages: [multiVersionSelfApp()] }, async (context) => {
        const download = await request(context, 'GET', '/api/v1/catalog/app.tekit/apk');
        assert.equal(download.status, 200);
        assert.equal(download.headers['content-type'], 'application/vnd.android.package-archive');
        assert.equal(Number(download.headers['content-length']), SELF_APP_V2.length);
        assert.deepEqual(download.body, SELF_APP_V2);

        const missingPackage = await requestJson(context, 'GET', '/api/v1/catalog/app.missing/apk');
        assert.equal(missingPackage.status, 404);
        assert.equal(missingPackage.json.error, 'NOT_FOUND');

        const traversal = await requestJson(context, 'GET', '/api/v1/catalog/..%2Fsecret/apk');
        assert.equal(traversal.status, 400);
        assert.match(traversal.json.message, /invalid package name/);

        const badEncoding = await requestJson(context, 'GET', '/api/v1/catalog/%zz/apk');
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
            const response = await requestJson(context, method, requestPath);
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
            ['POST', '/api/v1/devices'],
            ['GET', '/api/v1/catalog'],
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
    }));
