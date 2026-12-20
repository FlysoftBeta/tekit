'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const { parsePrimaryReceipt } = require('../primary-receipt');

const digest = '0123456789abcdef'.repeat(4);
const prefix = `tekit-adb: primary-ready user=99999 versionCode=2147483647 sha256=${digest}`;
const product = ' productVersion=3.0.0';
const ready = prefix + product;

test('decodes the product version with or without an Android package version name', () => {
    const info = {
        userId: 99999, versionCode: 2147483647, sha256: digest, versionName: null, productVersion: '3.0.0',
    };
    assert.deepEqual(parsePrimaryReceipt(ready), info);
    assert.deepEqual(parsePrimaryReceipt(prefix + ' versionName=3.0.0-dev_1+110' + product), {
        ...info, versionName: '3.0.0-dev_1+110',
    });
    assert.deepEqual(parsePrimaryReceipt(prefix + ' productVersion=0.12.34'), {
        ...info, productVersion: '0.12.34',
    });
});

test('rejects noncanonical IDs, digest encodings and ambiguous receipt lines', () => {
    for (const line of [
        ...['0', '01', '-1', '100000'].map(id => ready.replace('99999', id)),
        ...['0', '01', '2147483648'].map(code => ready.replace('2147483647', code)),
        ...[digest.slice(1), digest.toUpperCase(), digest + '0', 'g'.repeat(64)].map(hash => ready.replace(digest, hash)),
        ready.replace(` sha256=${digest}`, ''),
        ...['', 'a'.repeat(129), 'debug build'].map(name => `${prefix} versionName=${name}${product}`),
        ready + ' user=11', 'log: ' + ready, ready + '\n',
    ]) {
        assert.equal(parsePrimaryReceipt(line), null, line);
    }
});

test('requires a canonical product version as the final receipt field', () => {
    for (const line of [
        prefix, prefix + ' versionName=tekit', ready + ' versionName=tekit', ready + product,
        ...['', '3.0', 'v3.0.0', '03.0.0', '3.00.0', '3.0.00', '3.0.0.0', '3.0.0-dev', '3.0.-1']
            .map(version => `${prefix} productVersion=${version}`),
    ]) {
        assert.equal(parsePrimaryReceipt(line), null, line);
    }
});
