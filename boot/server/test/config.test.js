'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const { loadConfig } = require('../src/config');

const PACKAGE_DIR = path.join(__dirname, '..');
const EXAMPLE_PATH = path.join(PACKAGE_DIR, 'config.example.json');
const PEM = '-----BEGIN CERTIFICATE-----\ncert\n-----END CERTIFICATE-----\n';

function baseConfig() {
    return {
        listen: { host: '127.0.0.1', port: 8080 },
        publicUrl: 'http://192.168.1.10:8080',
        adminToken: 'admin-token',
        selfPackage: 'app.tekit',
        download: { scheme: 'https', host: 'api.changyan.com', pathPrefix: '/tekit/apk/' },
        vpnPackages: ['com.iflytek.mdmstore', 'com.iflytek.mdmservice'],
        mitm: { certs: [{ hostPattern: '*.changyan.com', pemFile: 'certs/iflytek.pem' }] },
        dataDir: 'data',
        apps: [{ apk: 'apks/tekit.apk', package: 'app.tekit', appId: 1922656, name: 'tekit', rating: 5 }],
    };
}

async function withTempDir(fn) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-config-test-'));
    try {
        return await fn(dir);
    } finally {
        fs.rmSync(dir, { recursive: true, force: true });
    }
}

function writeConfig(dir, config) {
    fs.mkdirSync(path.join(dir, 'certs'), { recursive: true });
    fs.writeFileSync(path.join(dir, 'certs', 'iflytek.pem'), PEM);
    const configPath = path.join(dir, 'config.json');
    fs.writeFileSync(configPath, JSON.stringify(config, null, 2));
    return configPath;
}

function writeRawConfig(dir, text) {
    const configPath = path.join(dir, 'config.json');
    fs.writeFileSync(configPath, text);
    return configPath;
}

test('config.example.json is valid and resolves like the deployed server', () =>
    withTempDir(async (dir) => {
        const example = JSON.parse(fs.readFileSync(EXAMPLE_PATH, 'utf8'));
        // The example references the (gitignored) real certificate; point the
        // fixture at a generated PEM so the test only validates the schema.
        example.mitm.certs = [{ hostPattern: example.mitm.certs[0].hostPattern, pemFile: 'certs/iflytek.pem' }];
        const configPath = writeConfig(dir, example);

        const config = loadConfig(configPath);

        assert.deepEqual(config.listen, { host: '0.0.0.0', port: 8080 });
        assert.equal(config.publicUrl, 'http://192.168.110.42:8080');
        assert.equal(config.adminToken, 'change-me');
        assert.equal(config.selfPackage, 'app.tekit');
        assert.deepEqual(config.download, { scheme: 'https', host: 'api.changyan.com', pathPrefix: '/tekit/apk/' });
        assert.deepEqual(config.vpnPackages, ['com.iflytek.mdmstore', 'com.iflytek.mdmservice']);
        assert.deepEqual(config.apps, [
            {
                apk: path.join(dir, '..', '..', 'android', 'app', 'build', 'outputs', 'apk', 'release', 'app-release.apk'),
                package: 'app.tekit',
                appId: 1922656,
                name: 'tekit',
                rating: 5,
            },
        ]);
        assert.equal(config.dataDir, path.join(dir, 'data'));
        assert.equal(config.configPath, configPath);
    }));

test('resolves dataDir, app APKs and pem files against the config directory', () =>
    withTempDir(async (dir) => {
        const config = loadConfig(writeConfig(dir, baseConfig()));

        assert.equal(config.dataDir, path.join(dir, 'data'));
        assert.equal(config.apps[0].apk, path.join(dir, 'apks', 'tekit.apk'));
        assert.deepEqual(config.mitm.certs, [{ hostPattern: '*.changyan.com', pem: PEM }]);
    }));

test('rejects unknown fields at the top level and in nested objects', () =>
    withTempDir(async (dir) => {
        const withBootNetwork = baseConfig();
        withBootNetwork.bootNetwork = { httpPort: 8081 };
        assert.throws(() => loadConfig(writeConfig(dir, withBootNetwork)), /config: unknown field "bootNetwork"/);

        const withListenExtra = baseConfig();
        withListenExtra.listen.timeout = 1;
        assert.throws(() => loadConfig(writeConfig(dir, withListenExtra)), /config\.listen: unknown field "timeout"/);

        const withCertExtra = baseConfig();
        withCertExtra.mitm.certs[0].pem = PEM;
        assert.throws(() => loadConfig(writeConfig(dir, withCertExtra)), /certs\[0\]: unknown field "pem"/);
    }));

test('rejects missing fields', () =>
    withTempDir(async (dir) => {
        const missingDataDir = baseConfig();
        delete missingDataDir.dataDir;
        assert.throws(() => loadConfig(writeConfig(dir, missingDataDir)), /config: missing field "dataDir"/);

        const missingApps = baseConfig();
        delete missingApps.apps;
        assert.throws(() => loadConfig(writeConfig(dir, missingApps)), /config: missing field "apps"/);

        const missingAppField = baseConfig();
        delete missingAppField.apps[0].rating;
        assert.throws(() => loadConfig(writeConfig(dir, missingAppField)), /apps\[0\]: missing field "rating"/);
    }));

test('rejects invalid values', () =>
    withTempDir(async (dir) => {
        const cases = [
            [(config) => (config.adminToken = ''), /field "adminToken" must not be empty/],
            [(config) => (config.publicUrl = 'not a url'), /field "publicUrl" must be an absolute URL/],
            [(config) => (config.publicUrl = 'ftp://host'), /field "publicUrl" must be an http\(s\) URL/],
            [(config) => (config.listen.port = 70000), /field "port" must be between 0 and 65535/],
            [(config) => (config.listen.port = '8080'), /field "port" must be an integer/],
            [(config) => (config.vpnPackages = ['ok', '']), /vpnPackages\[1\]: must be a non-empty string/],
            [(config) => (config.apps[0].package = '../evil'), /apps\[0\]: invalid package name/],
            [(config) => (config.apps[0].rating = -1), /apps\[0\]: field "rating" must be >= 0/],
            [(config) => (config.apps = {}), /apps: must be a JSON array/],
        ];
        for (const [mutate, pattern] of cases) {
            const config = baseConfig();
            mutate(config);
            assert.throws(() => loadConfig(writeConfig(dir, config)), pattern);
        }
    }));

test('reports a clear error when the config file is missing', () =>
    withTempDir(async (dir) => {
        assert.throws(
            () => loadConfig(path.join(dir, 'missing.json')),
            /config file not found: .*missing\.json \(copy config\.example\.json to config\.json and edit it\)/,
        );
    }));

test('rejects malformed JSON and unreadable pem files', () =>
    withTempDir(async (dir) => {
        assert.throws(() => loadConfig(writeRawConfig(dir, '{"listen":')), /invalid .*config\.json: /);

        const config = baseConfig();
        config.mitm.certs[0].pemFile = 'certs/missing.pem';
        assert.throws(() => loadConfig(writeConfig(dir, config)), /certs\[0\]: cannot read pemFile .*missing\.pem/);
    }));
