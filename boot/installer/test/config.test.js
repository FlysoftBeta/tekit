'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');

const { normalizeConfig } = require('../src/config');

const EXAMPLE_PATH = path.join(__dirname, '..', '..', '..', 'data', 'config.examples', 'installer.json');

function config(appConfig) {
    return { appConfig };
}

test('catalogs may be empty and default to an empty array', () => {
    assert.deepEqual(normalizeConfig(config({ catalogs: [] })), { appConfig: { catalogs: [] } });
    assert.deepEqual(normalizeConfig(config({})), { appConfig: { catalogs: [] } });
});

test('catalog urls are normalized and validated', () => {
    assert.deepEqual(
        normalizeConfig(config({ catalogs: ['https://catalog.example/api/v1/manifest'] })),
        { appConfig: { catalogs: ['https://catalog.example/api/v1/manifest'] } },
    );
    assert.throws(() => normalizeConfig(config({ catalogs: ['ftp://catalog.example'] })), /http/);
    assert.throws(() => normalizeConfig(config({ catalogs: ['https://a.example/x?y=1'] })), /query/);
    assert.throws(() => normalizeConfig(config({ catalogs: 'https://a.example' })), /catalogs/);
});

test('download, mitm and mocks are optional and strictly validated', () => {
    const full = normalizeConfig(
        config({
            catalogs: ['https://catalog.example/api/v1/manifest'],
            download: { scheme: 'https', host: 'api.changyan.com', pathPrefix: '/tekit/apk/' },
            mitm: { certs: [{ hostPattern: '*.changyan.com', pem: 'PEM' }] },
            mocks: { teaManage: false, userStrategy: true, devStrategy: true, wobSite: true, appSite: true },
        }),
    );
    assert.deepEqual(full.appConfig.download, {
        scheme: 'https',
        host: 'api.changyan.com',
        pathPrefix: '/tekit/apk/',
    });
    assert.equal(full.appConfig.mitm.certs[0].hostPattern, '*.changyan.com');
    assert.equal(full.appConfig.mocks.teaManage, false);

    assert.throws(() => normalizeConfig(config({ mocks: { bogus: true } })), /bogus/);
    assert.throws(() => normalizeConfig(config({ mocks: { teaManage: 1 } })), /teaManage/);
    assert.throws(() => normalizeConfig(config({ mitm: { certs: 'x' } })), /certs/);
    assert.throws(() => normalizeConfig(config({ download: { scheme: 1 } })), /download/);
});

test('top-level and appConfig unknown fields are rejected', () => {
    assert.throws(() => normalizeConfig({ appConfig: { catalogs: [] }, extra: 1 }), /extra/);
    assert.throws(() => normalizeConfig(config({ catalogs: [], extra: 1 })), /extra/);
    assert.throws(() => normalizeConfig({}), /appConfig/);
    assert.throws(() => normalizeConfig([]), /JSON/);
});

test('the deployed example documents catalogs, download and mocks', () => {
    const raw = JSON.parse(fs.readFileSync(EXAMPLE_PATH, 'utf8'));
    const normalized = normalizeConfig(raw);
    assert.deepEqual(normalized.appConfig.catalogs, []);
    assert.deepEqual(normalized.appConfig.download, {
        scheme: 'https',
        host: 'api.changyan.com',
        pathPrefix: '/tekit/apk/',
    });
    assert.deepEqual(normalized.appConfig.mocks, {
        teaManage: true,
        userStrategy: true,
        devStrategy: true,
        wobSite: true,
        appSite: true,
    });
});
