'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');

const { configCandidates, findConfigFile, loadConfig, loadConfigFromSearch } = require('../src/config');
const { withTempDir } = require('./support');

const PACKAGE_DIR = path.join(__dirname, '..');
const EXAMPLE_PATH = path.join(__dirname, '..', '..', '..', 'data', 'config.examples', 'catalog.json');

function minimalConfig() {
    return { listen: { host: '127.0.0.1', port: 8080 }, publicUrl: 'http://192.168.1.10:8080' };
}

/** Writes `<root>/data/config/catalog.json` and returns its path. */
function writeConfig(root, raw) {
    const configPath = path.join(root, 'data', 'config', 'catalog.json');
    fs.mkdirSync(path.dirname(configPath), { recursive: true });
    fs.writeFileSync(configPath, typeof raw === 'string' ? raw : `${JSON.stringify(raw, null, 2)}\n`);
    return configPath;
}

test('data/config.examples/catalog.json is the minimal deployed config', () =>
    withTempDir(async (dir) => {
        const example = JSON.parse(fs.readFileSync(EXAMPLE_PATH, 'utf8'));
        assert.deepEqual(Object.keys(example).sort(), ['listen', 'publicUrl']);
        assert.deepEqual(Object.keys(example.listen).sort(), ['host', 'port']);

        const configPath = writeConfig(dir, example);
        const config = loadConfig(configPath);
        assert.deepEqual(config.listen, { host: '0.0.0.0', port: 8080 });
        assert.equal(config.publicUrl, 'http://127.0.0.1:8080');
        assert.equal(config.configPath, configPath);
    }));

test('derives the data root from the config location', () =>
    withTempDir((dir) => {
        const config = loadConfig(writeConfig(dir, minimalConfig()));
        assert.equal(config.dataRoot, path.join(dir, 'data'));
        assert.equal(config.dataDir, path.join(dir, 'data', 'catalog'));
    }));

test('searches cwd, then the repository data directory, then a packaged data directory', () =>
    withTempDir((dir) => {
        const cwd = path.join(dir, 'run');
        const dirname = path.join(dir, 'repo', 'boot', 'catalog', 'src');
        assert.deepEqual(configCandidates({ cwd, dirname }), [
            path.join(cwd, 'data', 'config', 'catalog.json'),
            path.join(dir, 'repo', 'data', 'config', 'catalog.json'),
            path.join(dir, 'repo', 'boot', 'data', 'config', 'catalog.json'),
        ]);
    }));

test('finds the first existing config and derives its data directory', () =>
    withTempDir(async (dir) => {
        const cwd = path.join(dir, 'run');
        const dirname = path.join(dir, 'repo', 'boot', 'catalog', 'src');
        const repoConfig = writeConfig(path.join(dir, 'repo'), { ...minimalConfig(), publicUrl: 'http://repo.test' });
        const bootConfig = writeConfig(path.join(dir, 'repo', 'boot'), {
            ...minimalConfig(),
            publicUrl: 'http://boot.test',
        });
        const cwdConfig = writeConfig(cwd, { ...minimalConfig(), publicUrl: 'http://cwd.test' });

        assert.equal(findConfigFile({ cwd, dirname }), cwdConfig);
        assert.equal(loadConfigFromSearch({ cwd, dirname }).publicUrl, 'http://cwd.test');

        fs.rmSync(cwdConfig);
        assert.equal(findConfigFile({ cwd, dirname }), repoConfig);
        assert.equal(loadConfigFromSearch({ cwd, dirname }).dataDir, path.join(dir, 'repo', 'data', 'catalog'));

        fs.rmSync(repoConfig);
        assert.equal(findConfigFile({ cwd, dirname }), bootConfig);
        assert.equal(loadConfigFromSearch({ cwd, dirname }).publicUrl, 'http://boot.test');

        fs.rmSync(bootConfig);
        assert.throws(() => findConfigFile({ cwd, dirname }), /config file not found; looked for:/);
    }));

test('rejects unknown fields at the top level and in listen', () =>
    withTempDir((dir) => {
        const cases = [
            [(config) => (config.adminToken = 'secret'), /config: unknown field "adminToken"/],
            [(config) => (config.bootNetwork = {}), /config: unknown field "bootNetwork"/],
            [(config) => (config.dataDir = './data'), /config: unknown field "dataDir"/],
            [(config) => (config.listen.timeout = 1), /config\.listen: unknown field "timeout"/],
        ];
        for (const [mutate, pattern] of cases) {
            const config = minimalConfig();
            mutate(config);
            assert.throws(() => loadConfig(writeConfig(dir, config)), pattern);
        }
    }));

test('rejects missing fields', () =>
    withTempDir((dir) => {
        const cases = [
            [(config) => delete config.listen, /config: missing field "listen"/],
            [(config) => delete config.publicUrl, /config: missing field "publicUrl"/],
            [(config) => delete config.listen.port, /config\.listen: missing field "port"/],
        ];
        for (const [mutate, pattern] of cases) {
            const config = minimalConfig();
            mutate(config);
            assert.throws(() => loadConfig(writeConfig(dir, config)), pattern);
        }
    }));

test('rejects invalid values', () =>
    withTempDir((dir) => {
        const cases = [
            [(config) => (config.listen.host = ''), /field "host" must not be empty/],
            [(config) => (config.listen.port = 70000), /field "port" must be between 0 and 65535/],
            [(config) => (config.listen.port = '8080'), /field "port" must be an integer/],
            [(config) => (config.publicUrl = 'not a url'), /field "publicUrl" must be an absolute URL/],
            [(config) => (config.publicUrl = 'ftp://host'), /field "publicUrl" must be an http\(s\) URL/],
            [(config) => (config.publicUrl = ''), /field "publicUrl" must not be empty/],
            [(config) => (config.listen = '0.0.0.0:8080'), /config\.listen: must be a JSON object/],
        ];
        for (const [mutate, pattern] of cases) {
            const config = minimalConfig();
            mutate(config);
            assert.throws(() => loadConfig(writeConfig(dir, config)), pattern);
        }
    }));

test('reports missing and malformed config files', () =>
    withTempDir((dir) => {
        assert.throws(() => loadConfig(path.join(dir, 'missing.json')), /config file not found: .*missing\.json/);

        const configPath = writeConfig(dir, '{"listen":');
        assert.throws(() => loadConfig(configPath), /invalid .*catalog\.json: /);
    }));

test('tolerates a UTF-8 BOM from Windows editors', () =>
    withTempDir((dir) => {
        const config = minimalConfig();
        const configPath = writeConfig(dir, `\ufeff${JSON.stringify(config)}`);
        assert.equal(loadConfig(configPath).publicUrl, config.publicUrl);
    }));
