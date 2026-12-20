'use strict';

const { createHash } = require('node:crypto');
const { createReadStream } = require('node:fs');

async function apkSha256(file) {
    const hash = createHash('sha256');
    for await (const chunk of createReadStream(file)) hash.update(chunk);
    return hash.digest('hex');
}

function isPrimaryReceiptLine(line) {
    return /^\s*tekit-adb: primary-ready/.test(line);
}

// Bootstrap emits one line after verifying the selected profile and its installed base APK.
const PRIMARY_READY = /^tekit-adb: primary-ready user=([1-9]\d{0,4}) versionCode=([1-9]\d{0,9}) sha256=([0-9a-f]{64})(?: versionName=([A-Za-z0-9._+-]{1,128}))? productVersion=((?:0|[1-9]\d*)(?:\.(?:0|[1-9]\d*)){2})$/;

function parsePrimaryReceipt(line) {
    const match = PRIMARY_READY.exec(line);
    if (!match || Number(match[2]) > 0x7fffffff) return null;
    return {
        userId: Number(match[1]),
        versionCode: Number(match[2]),
        sha256: match[3],
        versionName: match[4] ?? null,
        productVersion: match[5],
    };
}

module.exports = { apkSha256, isPrimaryReceiptLine, parsePrimaryReceipt };
