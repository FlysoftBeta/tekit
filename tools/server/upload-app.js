#!/usr/bin/env node
'use strict';

const crypto = require('crypto');
const fs = require('fs');
const http = require('http');
const https = require('https');
const zlib = require('zlib');

const USAGE = [
    'Usage: upload-app.js --server <url> --admin-token <token> --apk <path>',
    '                     --package <packageName> --app-id <id> --name <name> [--rating <rating>]',
].join('\n');

// ───────────────────────── ZIP reader ─────────────────────────

function zipEntries(buf) {
    let eocdOff = -1;
    for (let i = buf.length - 22; i >= Math.max(0, buf.length - 65558); i--) {
        if (buf.readUInt32LE(i) === 0x06054b50) {
            eocdOff = i;
            break;
        }
    }
    if (eocdOff < 0) throw new Error('not a zip archive');
    const cdOff = buf.readUInt32LE(eocdOff + 16);
    const cdCount = buf.readUInt16LE(eocdOff + 10);
    const entries = [];
    let p = cdOff;
    for (let i = 0; i < cdCount; i++) {
        if (buf.readUInt32LE(p) !== 0x02014b50) throw new Error('corrupt zip central directory');
        const method = buf.readUInt16LE(p + 10);
        const cSize = buf.readUInt32LE(p + 20);
        const nameLen = buf.readUInt16LE(p + 28);
        const extraLen = buf.readUInt16LE(p + 30);
        const commentLen = buf.readUInt16LE(p + 32);
        const localOff = buf.readUInt32LE(p + 42);
        const name = buf.slice(p + 46, p + 46 + nameLen).toString('utf8');
        entries.push({ name, method, cSize, localOff });
        p += 46 + nameLen + extraLen + commentLen;
    }
    return { entries, cdOff };
}

function zipExtract(buf, entry) {
    const p = entry.localOff;
    if (buf.readUInt32LE(p) !== 0x04034b50) throw new Error('corrupt zip local header');
    const nameLen = buf.readUInt16LE(p + 26);
    const extraLen = buf.readUInt16LE(p + 28);
    const dataOff = p + 30 + nameLen + extraLen;
    const raw = buf.slice(dataOff, dataOff + entry.cSize);
    if (entry.method === 0) return raw;
    if (entry.method === 8) return zlib.inflateRawSync(raw);
    throw new Error(`unsupported zip compression method ${entry.method}`);
}

// ───────────────── Android binary XML parser ──────────────────

function parseStringPool(buf, off) {
    const stringCount = buf.readUInt32LE(off + 8);
    const flags = buf.readUInt32LE(off + 16);
    const stringsStart = buf.readUInt32LE(off + 20);
    const isUtf8 = (flags & (1 << 8)) !== 0;
    const offsets = [];
    for (let i = 0; i < stringCount; i++) offsets.push(buf.readUInt32LE(off + 28 + i * 4));
    const base = off + stringsStart;
    const strings = [];
    for (const offset of offsets) {
        let p = base + offset;
        if (isUtf8) {
            let charLen = buf[p++];
            if (charLen & 0x80) charLen = ((charLen & 0x7f) << 8) | buf[p++];
            let byteLen = buf[p++];
            if (byteLen & 0x80) byteLen = ((byteLen & 0x7f) << 8) | buf[p++];
            strings.push(buf.slice(p, p + byteLen).toString('utf8'));
        } else {
            let charLen = buf.readUInt16LE(p);
            p += 2;
            if (charLen & 0x8000) {
                charLen = ((charLen & 0x7fff) << 16) | buf.readUInt16LE(p);
                p += 2;
            }
            strings.push(buf.slice(p, p + charLen * 2).toString('utf16le'));
        }
    }
    return strings;
}

function parseAndroidManifest(buf) {
    if (buf.readUInt16LE(0) !== 0x0003) throw new Error('AndroidManifest.xml is not binary XML');
    let off = 8;

    let strings = [];
    if (buf.readUInt16LE(off) === 0x0001) {
        const poolSize = buf.readUInt32LE(off + 4);
        strings = parseStringPool(buf, off);
        off += poolSize;
    }

    const resIds = [];
    if (buf.readUInt16LE(off) === 0x0180) {
        const hdrSize = buf.readUInt16LE(off + 2);
        const chunkSize = buf.readUInt32LE(off + 4);
        const count = (chunkSize - hdrSize) / 4;
        for (let i = 0; i < count; i++) resIds.push(buf.readUInt32LE(off + hdrSize + i * 4));
        off += chunkSize;
    }

    let versionCode = null;
    let versionName = null;
    while (off + 8 <= buf.length) {
        const type = buf.readUInt16LE(off);
        const chunkSize = buf.readUInt32LE(off + 4);
        if (chunkSize < 8) break;
        if (type === 0x0102) {
            const elemNameIdx = buf.readUInt32LE(off + 20);
            const attrStartRel = buf.readUInt16LE(off + 24);
            const attrSize = buf.readUInt16LE(off + 26) || 20;
            const attrCount = buf.readUInt16LE(off + 28);
            const elemName = elemNameIdx >= 0 && elemNameIdx < strings.length ? strings[elemNameIdx] : '';
            if (elemName === 'manifest') {
                const attrBase = off + 16 + attrStartRel;
                for (let i = 0; i < attrCount; i++) {
                    const ao = attrBase + i * attrSize;
                    if (ao + 20 > buf.length) break;
                    const aNameIdx = buf.readUInt32LE(ao + 4);
                    const aRawValue = buf.readInt32LE(ao + 8);
                    const tvType = buf[ao + 15];
                    const tvData = buf.readUInt32LE(ao + 16);
                    const nameStr = aNameIdx >= 0 && aNameIdx < strings.length ? strings[aNameIdx] : '';
                    const resId = aNameIdx >= 0 && aNameIdx < resIds.length ? resIds[aNameIdx] : 0;
                    if (resId === 0x0101021b || nameStr === 'versionCode') {
                        versionCode = tvData >>> 0;
                    }
                    if (resId === 0x0101021c || nameStr === 'versionName') {
                        if (tvType === 0x03 && tvData < strings.length) {
                            versionName = strings[tvData];
                        } else if (aRawValue >= 0 && aRawValue < strings.length) {
                            versionName = strings[aRawValue];
                        } else {
                            versionName = String(tvData);
                        }
                    }
                }
                break;
            }
        }
        off += chunkSize;
    }
    return { versionCode, versionName };
}

// ───────────────── ASN.1 DER / PKCS#7 certificate extraction ──

function readDer(buf, offset) {
    const start = offset;
    const tag = buf[offset++];
    let len;
    if (buf[offset] < 0x80) {
        len = buf[offset++];
    } else {
        const n = buf[offset++] & 0x7f;
        len = 0;
        for (let i = 0; i < n; i++) len = len * 256 + buf[offset++];
    }
    return { tag, start, dataOff: offset, dataLen: len, totalLen: offset - start + len };
}

function derChildren(buf, elem) {
    const children = [];
    let p = elem.dataOff;
    const end = elem.dataOff + elem.dataLen;
    while (p < end) {
        const child = readDer(buf, p);
        children.push(child);
        p = child.start + child.totalLen;
    }
    return children;
}

function extractFirstCertFromPkcs7(pkcs7) {
    try {
        const root = readDer(pkcs7, 0);
        const content = derChildren(pkcs7, root).find((child) => child.tag === 0xa0);
        if (!content) return null;
        const signedData = derChildren(pkcs7, content)[0];
        const certificates = derChildren(pkcs7, signedData).find((child) => child.tag === 0xa0);
        if (!certificates) return null;
        const first = derChildren(pkcs7, certificates)[0];
        if (!first) return null;
        return pkcs7.slice(first.start, first.start + first.totalLen);
    } catch (e) {
        return null;
    }
}

// ──────────── APK Signing Block v2/v3 certificate extraction ─

function extractCertFromV2Block(buf, off) {
    const signerOff = off + 4;
    let p = signerOff + 4;
    const signedDataLen = buf.readUInt32LE(p);
    p += 4 + signedDataLen;
    // signatures follow the signed data; certificates are the second field of it
    p = signerOff + 4 + 4;
    const digestsLen = buf.readUInt32LE(p);
    p += 4 + digestsLen;
    const certsLen = buf.readUInt32LE(p);
    p += 4;
    if (certsLen < 4) return null;
    const certLen = buf.readUInt32LE(p);
    p += 4;
    return buf.slice(p, p + certLen);
}

function extractSigningBlockCert(apkBuf, cdOff) {
    if (cdOff < 32) return null;
    if (apkBuf.slice(cdOff - 16, cdOff).toString('ascii') !== 'APK Sig Block 42') return null;
    const blockSizeLow = apkBuf.readUInt32LE(cdOff - 24);
    const blockSizeHigh = apkBuf.readUInt32LE(cdOff - 20);
    if (blockSizeHigh > 0) return null;
    const blockStart = cdOff - blockSizeLow - 8;
    if (blockStart < 0) return null;
    let pos = blockStart + 8;
    const pairsEnd = cdOff - 24;
    while (pos + 12 <= pairsEnd) {
        const pairSize = apkBuf.readUInt32LE(pos);
        const id = apkBuf.readUInt32LE(pos + 8);
        if (id === 0x7109871a || id === 0xf05368c0) {
            try {
                return extractCertFromV2Block(apkBuf, pos + 12);
            } catch (e) {
                return null;
            }
        }
        pos += 8 + pairSize;
    }
    return null;
}

// ───────────────────────── APK analysis ───────────────────────

function md5Hex(buf) {
    return crypto.createHash('md5').update(buf).digest('hex');
}

function analyzeApk(apkPath) {
    const apkBuf = fs.readFileSync(apkPath);
    const { entries, cdOff } = zipEntries(apkBuf);
    const manifestEntry = entries.find((entry) => entry.name === 'AndroidManifest.xml');
    if (!manifestEntry) throw new Error('APK has no AndroidManifest.xml');
    const { versionCode, versionName } = parseAndroidManifest(zipExtract(apkBuf, manifestEntry));
    if (!Number.isInteger(versionCode)) throw new Error('cannot read versionCode from AndroidManifest.xml');
    if (typeof versionName !== 'string') throw new Error('cannot read versionName from AndroidManifest.xml');

    let certDer = null;
    for (const ext of ['.RSA', '.DSA', '.EC']) {
        const entry = entries.find((item) => item.name.startsWith('META-INF/') && item.name.endsWith(ext));
        if (entry) {
            certDer = extractFirstCertFromPkcs7(zipExtract(apkBuf, entry));
            if (certDer) break;
        }
    }
    if (!certDer) certDer = extractSigningBlockCert(apkBuf, cdOff);

    return {
        versionCode,
        versionName,
        size: apkBuf.length,
        md5: md5Hex(apkBuf),
        signature: certDer ? md5Hex(certDer) : null,
    };
}

// ───────────────────────── CLI / upload ───────────────────────

function requireValue(value, option) {
    if (value === undefined) throw new Error(`missing value for ${option}`);
    return value;
}

function parseArgs(argv) {
    const args = {};
    for (let i = 0; i < argv.length; i++) {
        const option = argv[i];
        switch (option) {
            case '--server':
                args.server = requireValue(argv[++i], option);
                break;
            case '--admin-token':
                args.adminToken = requireValue(argv[++i], option);
                break;
            case '--apk':
                args.apk = requireValue(argv[++i], option);
                break;
            case '--package':
                args.packageName = requireValue(argv[++i], option);
                break;
            case '--app-id':
                args.appId = requireValue(argv[++i], option);
                break;
            case '--name':
                args.name = requireValue(argv[++i], option);
                break;
            case '--rating':
                args.rating = requireValue(argv[++i], option);
                break;
            case '-h':
            case '--help':
                console.log(USAGE);
                process.exit(0);
                break;
            default:
                throw new Error(`unknown argument: ${option}`);
        }
    }
    for (const [key, option] of [
        ['server', '--server'],
        ['adminToken', '--admin-token'],
        ['apk', '--apk'],
        ['packageName', '--package'],
        ['appId', '--app-id'],
        ['name', '--name'],
    ]) {
        if (!args[key]) throw new Error(`missing required argument ${option}`);
    }
    if (!/^-?\d+$/.test(args.appId)) throw new Error(`--app-id must be an integer: ${args.appId}`);
    if (args.rating === undefined) {
        args.rating = '4';
    } else if (!/^\d+$/.test(args.rating)) {
        throw new Error(`--rating must be a non-negative integer: ${args.rating}`);
    }
    if (!fs.existsSync(args.apk) || !fs.statSync(args.apk).isFile()) {
        throw new Error(`APK not found: ${args.apk}`);
    }
    let serverUrl;
    try {
        serverUrl = new URL(args.server);
    } catch (e) {
        throw new Error(`invalid --server URL: ${args.server}`);
    }
    if (serverUrl.protocol !== 'http:' && serverUrl.protocol !== 'https:') {
        throw new Error(`--server must use http or https: ${args.server}`);
    }
    return { ...args, serverUrl };
}

function uploadApk(args, info) {
    const basePath = args.serverUrl.pathname.replace(/\/+$/, '');
    const path =
        `${basePath}/api/v1/admin/apps/${encodeURIComponent(args.packageName)}/${info.versionCode}/` +
        `${encodeURIComponent(info.versionName)}?appId=${encodeURIComponent(args.appId)}` +
        `&name=${encodeURIComponent(args.name)}&rating=${encodeURIComponent(args.rating)}` +
        `&signature=${encodeURIComponent(info.signature)}`;
    return new Promise((resolve, reject) => {
        const transport = args.serverUrl.protocol === 'https:' ? https : http;
        const request = transport.request(
            {
                protocol: args.serverUrl.protocol,
                hostname: args.serverUrl.hostname,
                port: args.serverUrl.port,
                method: 'PUT',
                path,
                headers: {
                    Authorization: `Bearer ${args.adminToken}`,
                    'Content-Type': 'application/vnd.android.package-archive',
                    'Content-Length': info.size,
                },
            },
            (response) => {
                let body = '';
                response.setEncoding('utf8');
                response.on('data', (chunk) => {
                    body += chunk;
                });
                response.on('end', () => {
                    if (response.statusCode !== 200) {
                        reject(new Error(`server answered ${response.statusCode}: ${body.trim()}`));
                    } else {
                        resolve(body);
                    }
                });
            },
        );
        request.on('error', reject);
        fs.createReadStream(args.apk).pipe(request);
    });
}

async function main() {
    const args = parseArgs(process.argv.slice(2));
    const info = analyzeApk(args.apk);
    if (!info.signature) throw new Error('cannot read the signing certificate; is the APK signed?');
    console.log(`analyzed ${args.apk}`);
    console.log(`  version   ${info.versionName} (${info.versionCode})`);
    console.log(`  size      ${info.size}`);
    console.log(`  md5       ${info.md5}`);
    console.log(`  signature ${info.signature}`);
    const response = await uploadApk(args, info);
    console.log(`uploaded ${args.packageName} ${info.versionName} (${info.versionCode})`);
    console.log(response.trim());
}

main().catch((error) => {
    console.error(`error: ${error.message}`);
    process.exit(1);
});
