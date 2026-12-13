'use strict';

// Loads the combined PEM used by the HTTPS listener. The file holds the
// private key and the certificate chain; the same text is passed as both `key`
// and `cert` to tls.createSecureContext.

const fs = require('node:fs');
const tls = require('node:tls');

const PRIVATE_KEY_BLOCK = /-----BEGIN (?:RSA |EC |ENCRYPTED )?PRIVATE KEY-----/;
const CERTIFICATE_BLOCK = /-----BEGIN CERTIFICATE-----/;

function loadCertPem(pemPath) {
  let text;
  try {
    text = fs.readFileSync(pemPath, 'utf8');
  } catch (err) {
    throw new Error(`cert: cannot read ${pemPath}: ${err.message}`);
  }
  if (text.charCodeAt(0) === 0xfeff) {
    text = text.slice(1);
  }
  if (text.trim() === '') {
    throw new Error(`cert: ${pemPath} is empty`);
  }
  if (!PRIVATE_KEY_BLOCK.test(text)) {
    throw new Error(`cert: ${pemPath} has no private key PEM block`);
  }
  if (!CERTIFICATE_BLOCK.test(text)) {
    throw new Error(`cert: ${pemPath} has no certificate PEM block`);
  }

  try {
    tls.createSecureContext({ key: text, cert: text });
  } catch (err) {
    throw new Error(`cert: invalid PEM in ${pemPath}: ${err.message}`);
  }
  return text;
}

module.exports = { loadCertPem };
