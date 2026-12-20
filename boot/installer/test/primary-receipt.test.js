'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const { parsePrimaryReceipt } = require('../primary-receipt');

const digest = '0123456789abcdef'.repeat(4);
const prefix = `tekit-adb: primary-ready user=99999 versionCode=110 sha256=${digest} versionName=tekit`;
const product = ' productVersion=3.0.0';
const ready = prefix + product;

test('decodes a fixed Android package identity with independently varying product versions', () => {
    const info = {
        userId: 99999, versionCode: 110, sha256: digest, versionName: 'tekit', productVersion: '3.0.0',
    };
    assert.deepEqual(parsePrimaryReceipt(ready), info);
    assert.deepEqual(parsePrimaryReceipt(ready.replace('user=99999', 'user=1')), {
        ...info, userId: 1,
    });
    for (const productVersion of ['0.0.1', '3.1.4']) {
        assert.deepEqual(parsePrimaryReceipt(`${prefix} productVersion=${productVersion}`), {
            ...info, productVersion,
        });
    }
});

test('requires versionCode=110 and versionName=tekit', () => {
    for (const line of [
        ...['0', '109', '111', '0110', '2147483647'].map(code =>
            ready.replace('versionCode=110', `versionCode=${code}`)),
        ...['', 'Tekit', '3.0.0', 'tekit-dev'].map(name =>
            ready.replace('versionName=tekit', `versionName=${name}`)),
        ready.replace(' versionCode=110', ''),
        ready.replace(' versionName=tekit', ''),
    ]) {
        assert.equal(parsePrimaryReceipt(line), null, line);
    }
});

test('rejects noncanonical IDs, digest encodings and ambiguous receipt lines', () => {
    for (const line of [
        ...['0', '01', '-1', '100000'].map(id => ready.replace('user=99999', `user=${id}`)),
        ...[digest.slice(1), digest.toUpperCase(), digest + '0', 'g'.repeat(64)].map(hash => ready.replace(digest, hash)),
        ready.replace(` sha256=${digest}`, ''),
        ready + ' user=11', 'log: ' + ready, ready + '\n',
    ]) {
        assert.equal(parsePrimaryReceipt(line), null, line);
    }
});

test('requires a canonical product version as the final receipt field', () => {
    for (const line of [
        prefix, ready + ' versionName=tekit', ready + product,
        ...['', '3.0', 'v3.0.0', '03.0.0', '3.00.0', '3.0.00', '3.0.0.0', '3.0.0-dev', '3.0.-1']
            .map(version => `${prefix} productVersion=${version}`),
    ]) {
        assert.equal(parsePrimaryReceipt(line), null, line);
    }
});
