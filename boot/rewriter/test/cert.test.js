'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { test } = require('node:test');

const { loadCertPem } = require('../cert');
const { CERT_PATH, makeTempDir, removeDir } = require('./helpers');

function tempFile(t, name, content) {
  const dir = makeTempDir('tekit-rewriter-cert-');
  t.after(() => removeDir(dir));
  const file = path.join(dir, name);
  fs.writeFileSync(file, content);
  return file;
}

test('loadCertPem returns the combined key and certificate PEM', () => {
  const pem = loadCertPem(CERT_PATH);
  assert.match(pem, /-----BEGIN PRIVATE KEY-----/);
  assert.match(pem, /-----BEGIN CERTIFICATE-----/);
  assert.equal(pem, fs.readFileSync(CERT_PATH, 'utf8'));
});

test('loadCertPem tolerates a UTF-8 BOM', t => {
  const file = tempFile(t, 'bom.pem', '\uFEFF' + fs.readFileSync(CERT_PATH, 'utf8'));
  assert.match(loadCertPem(file), /-----BEGIN CERTIFICATE-----/);
});

test('loadCertPem rejects a missing or empty file', t => {
  const dir = makeTempDir('tekit-rewriter-cert-');
  t.after(() => removeDir(dir));
  assert.throws(
    () => loadCertPem(path.join(dir, 'absent.pem')),
    /cert: cannot read .*absent\.pem/,
  );

  const empty = path.join(dir, 'empty.pem');
  fs.writeFileSync(empty, '');
  assert.throws(() => loadCertPem(empty), /cert: .*empty\.pem is empty/);
});

test('loadCertPem rejects a PEM without both a key and a certificate', t => {
  const pem = fs.readFileSync(CERT_PATH, 'utf8');
  const keyOnly = pem.slice(0, pem.indexOf('-----BEGIN CERTIFICATE-----'));
  const certOnly = pem.slice(pem.indexOf('-----BEGIN CERTIFICATE-----'));

  assert.throws(
    () => loadCertPem(tempFile(t, 'key.pem', keyOnly)),
    /has no certificate PEM block/,
  );
  assert.throws(
    () => loadCertPem(tempFile(t, 'cert.pem', certOnly)),
    /has no private key PEM block/,
  );
});

test('loadCertPem rejects an unparsable key/certificate pair', t => {
  const garbage = [
    '-----BEGIN PRIVATE KEY-----',
    'notbase64',
    '-----END PRIVATE KEY-----',
    '-----BEGIN CERTIFICATE-----',
    'notbase64',
    '-----END CERTIFICATE-----',
    '',
  ].join('\n');
  assert.throws(
    () => loadCertPem(tempFile(t, 'garbage.pem', garbage)),
    /cert: invalid PEM in .*garbage\.pem/,
  );
});
