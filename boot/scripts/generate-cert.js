'use strict';

const fs = require('node:fs');
const path = require('node:path');

const root = path.join(__dirname, '..');
const repo = path.join(root, '..');
const certFile = path.join(repo, 'develop', 'release', 'cert', 'iflytek.pem');
const target = path.join(root, 'network', 'src', 'cert.data.js');

if (!fs.existsSync(certFile)) {
    throw new Error(`missing build certificate: ${certFile}`);
}
const pem = fs.readFileSync(certFile, 'utf8');
fs.writeFileSync(target, `'use strict';\nmodule.exports = ${JSON.stringify(pem)};\n`);

console.log('generated the compiled-in certificate module for the boot network');
