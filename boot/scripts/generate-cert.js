'use strict';

const fs = require('node:fs');
const path = require('node:path');

const root = path.join(__dirname, '..');
const repo = path.join(root, '..');
const certFile = path.join(repo, 'develop', 'release', 'cert', 'iflytek.pem');

function generateCertModule(target) {
    if (!fs.existsSync(certFile)) {
        throw new Error(`missing build certificate: ${certFile}`);
    }
    const pem = fs.readFileSync(certFile, 'utf8');
    fs.writeFileSync(target, `'use strict';\nmodule.exports = ${JSON.stringify(pem)};\n`);
}

for (const target of [
    path.join(root, 'catalog', 'src', 'cert.data.js'),
    path.join(root, 'network', 'src', 'cert.data.js'),
]) {
    generateCertModule(target);
}

console.log('generated compiled-in certificate modules');
