'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const { parsePrimaryReceipt } = require('../primary-receipt');

const digest = '0123456789abcdef'.repeat(4);
const ready = 'tekit-adb: primary-ready user=99999 versionCode=2147483647 sha256=' + digest;

test('decodes a verified Primary package with or without a display version', () => {
    const info = { userId: 99999, versionCode: 2147483647, sha256: digest, versionName: null };
    assert.deepEqual(parsePrimaryReceipt(ready), info);
    assert.deepEqual(parsePrimaryReceipt(ready + ' versionName=3.0.0-dev_1+110'), {
        ...info, versionName: '3.0.0-dev_1+110',
    });
});

test('rejects noncanonical IDs, digest encodings and ambiguous receipt lines', () => {
    for (const line of [
        ...['0', '01', '-1', '100000'].map(id => ready.replace('99999', id)),
        ...['0', '01', '2147483648'].map(code => ready.replace('2147483647', code)),
        ...[digest.slice(1), digest.toUpperCase(), digest + '0', 'g'.repeat(64)].map(hash => ready.replace(digest, hash)),
        ready.split(' sha256=')[0], ready + ' versionName=', ready + ' versionName=' + 'a'.repeat(129),
        ready + ' versionName=debug build', ready + ' user=11', 'log: ' + ready, ready + '\n',
    ]) {
        assert.equal(parsePrimaryReceipt(line), null, line);
    }
});
