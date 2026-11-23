'use strict';

// The analyzer is tested against generated ZIP structures; a real signed APK is
// not committed as a test artifact.

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const { analyzeApk } = require('../src/apk');

/** Builds a ZIP with store-only entries; enough for the server's APK reader. */
function storedZip(entries) {
    const localParts = [];
    const centralParts = [];
    let offset = 0;
    for (const entry of entries) {
        const name = Buffer.from(entry.name, 'utf8');
        const data = Buffer.isBuffer(entry.data) ? entry.data : Buffer.from(entry.data, 'utf8');

        const local = Buffer.alloc(30);
        local.writeUInt32LE(0x04034b50, 0);
        local.writeUInt16LE(20, 4); // version needed
        local.writeUInt32LE(0, 14); // crc32 (not verified by the reader)
        local.writeUInt32LE(data.length, 18);
        local.writeUInt32LE(data.length, 22);
        local.writeUInt16LE(name.length, 26);
        localParts.push(local, name, data);

        const central = Buffer.alloc(46);
        central.writeUInt32LE(0x02014b50, 0);
        central.writeUInt16LE(20, 4);
        central.writeUInt16LE(20, 6);
        central.writeUInt32LE(0, 16); // crc32
        central.writeUInt32LE(data.length, 20);
        central.writeUInt32LE(data.length, 24);
        central.writeUInt16LE(name.length, 28);
        central.writeUInt32LE(offset, 42);
        centralParts.push(central, name);

        offset += local.length + name.length + data.length;
    }
    const centralDirectory = Buffer.concat(centralParts);
    const eocd = Buffer.alloc(22);
    eocd.writeUInt32LE(0x06054b50, 0);
    eocd.writeUInt16LE(entries.length, 8);
    eocd.writeUInt16LE(entries.length, 10);
    eocd.writeUInt32LE(centralDirectory.length, 12);
    eocd.writeUInt32LE(offset, 16);
    return Buffer.concat([...localParts, centralDirectory, eocd]);
}

async function withTempFile(name, data, fn) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-apk-test-'));
    try {
        const filePath = path.join(dir, name);
        fs.writeFileSync(filePath, data);
        return await fn(filePath);
    } finally {
        fs.rmSync(dir, { recursive: true, force: true });
    }
}

test('rejects a file that is not a ZIP archive', () =>
    withTempFile('broken.apk', Buffer.from('this is not a zip file'), (filePath) => {
        assert.throws(() => analyzeApk(filePath), /not a zip archive/);
    }));

test('rejects a ZIP without AndroidManifest.xml', () =>
    withTempFile('empty.apk', storedZip([{ name: 'classes.dex', data: 'dex' }]), (filePath) => {
        assert.throws(() => analyzeApk(filePath), /APK has no AndroidManifest\.xml/);
    }));

test('rejects a plain-text AndroidManifest.xml', () =>
    withTempFile(
        'manifest.apk',
        storedZip([{ name: 'AndroidManifest.xml', data: '<?xml version="1.0"?><manifest/>' }]),
        (filePath) => {
            assert.throws(() => analyzeApk(filePath), /AndroidManifest\.xml is not binary XML/);
        },
    ));

test('rejects a corrupt central directory', () =>
    withTempFile('corrupt.apk', storedZip([{ name: 'AndroidManifest.xml', data: 'x' }]), (filePath) => {
        const data = fs.readFileSync(filePath);
        const eocd = data.length - 22;
        const centralDirectory = data.readUInt32LE(eocd + 16);
        data.writeUInt32LE(0, centralDirectory);
        fs.writeFileSync(filePath, data);
        assert.throws(() => analyzeApk(filePath), /corrupt zip central directory/);
    }));
