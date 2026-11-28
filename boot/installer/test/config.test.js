'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const { loadConfig, normalizeConfig } = require('../src/config');

const EXAMPLE_PATH = path.join(__dirname, '..', '..', '..', 'data', 'config.examples', 'installer.json');

function tempDir(t) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-config-test-'));
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
    return dir;
}

test('loadConfig derives the data root from data/config/installer.json', (t) => {
    const root = tempDir(t);
    const configPath = path.join(root, 'data', 'config', 'installer.json');
    fs.mkdirSync(path.dirname(configPath), { recursive: true });
    fs.writeFileSync(configPath, JSON.stringify({ appConfig: { catalogs: [] } }));
    assert.deepEqual(loadConfig({ cwd: root }), {
        appConfig: { catalogs: [] },
        dataRoot: path.join(root, 'data'),
    });
});

test('appConfig is copied through unchanged', () => {
    const appConfig = {
        catalogs: ['https://catalog.example/api/v1/manifest'],
        mocks: { teaManage: false },
        futureField: { nested: [1, 2, 3] },
    };
    assert.deepEqual(normalizeConfig({ appConfig }), { appConfig });
});

test('only the config envelope is checked', () => {
    assert.throws(() => normalizeConfig({}), /appConfig/);
    assert.throws(() => normalizeConfig([]), /JSON/);
    assert.throws(() => normalizeConfig(null), /JSON/);
});

test('the deployed example loads unchanged', () => {
    const raw = JSON.parse(fs.readFileSync(EXAMPLE_PATH, 'utf8'));
    const normalized = normalizeConfig(raw);
    assert.deepEqual(normalized.appConfig, raw.appConfig);
});
