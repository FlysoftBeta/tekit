'use strict';

// APK analysis without external tools: reads versionCode/versionName from the
// binary AndroidManifest.xml, the signing certificate from the v1 PKCS#7 block
// (or the v2/v3 signing block) and hashes the file. Kept dependency-free so the
// server can import config.apps on startup.

const crypto = require('node:crypto');
const fs = require('node:fs');
const zlib = require('node:zlib');

const EOCD_SIGNATURE = 0x06054b50;
const CENTRAL_HEADER_SIGNATURE = 0x02014b50;
const LOCAL_HEADER_SIGNATURE = 0x04034b50;
const EOCD_MIN_SIZE = 22;
const EOCD_MAX_COMMENT = 0xffff;

// ───────────────────────── ZIP reader ─────────────────────────

function zipEntries(buf) {
    let eocdOff = -1;
    for (let i = buf.length - EOCD_MIN_SIZE; i >= Math.max(0, buf.length - EOCD_MIN_SIZE - EOCD_MAX_COMMENT); i--) {
        if (buf.readUInt32LE(i) === EOCD_SIGNATURE) {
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
        if (buf.readUInt32LE(p) !== CENTRAL_HEADER_SIGNATURE) throw new Error('corrupt zip central directory');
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
    if (buf.readUInt32LE(p) !== LOCAL_HEADER_SIGNATURE) throw new Error('corrupt zip local header');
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
    let labelRef = 0;
    let labelLiteral = null;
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
            if (elemName === 'manifest' || elemName === 'application') {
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
                    if (elemName === 'manifest') {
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
                    } else if (resId === 0x01010001 || nameStr === 'label') {
                        if (tvType === 0x03 && tvData < strings.length) {
                            labelLiteral = strings[tvData];
                        } else if (tvType === 0x01) {
                            labelRef = tvData >>> 0;
                        }
                    }
                }
            }
        }
        off += chunkSize;
    }
    return { versionCode, versionName, labelRef, labelLiteral };
}

// ───────────────────────── Resource table ─────────────────────

function parseResources(buf) {
    if (buf.length < 12 || buf.readUInt16LE(0) !== 0x0002) return null;
    let off = buf.readUInt16LE(2);
    let globalStrings = [];
    if (off + 8 <= buf.length && buf.readUInt16LE(off) === 0x0001) {
        globalStrings = parseStringPool(buf, off);
        off += buf.readUInt32LE(off + 4);
    }
    while (off + 8 <= buf.length) {
        const type = buf.readUInt16LE(off);
        const headerSize = buf.readUInt16LE(off + 2);
        const chunkSize = buf.readUInt32LE(off + 4);
        if (chunkSize < 8) break;
        if (type === 0x0200) {
            const packageEnd = off + chunkSize;
            const byType = new Map();
            let p = off + headerSize;
            while (p + 8 <= packageEnd) {
                const childType = buf.readUInt16LE(p);
                const childSize = buf.readUInt32LE(p + 4);
                if (childSize < 8) break;
                if (childType === 0x0201) {
                    const typeId = buf[p + 8];
                    const entryCount = buf.readUInt32LE(p + 12);
                    const entriesStart = p + buf.readUInt32LE(p + 16);
                    const childHeader = buf.readUInt16LE(p + 2);
                    const offsetsStart = p + childHeader;
                    const values = new Array(entryCount).fill(null);
                    for (let i = 0; i < entryCount; i++) {
                        const entryOffset = buf.readUInt32LE(offsetsStart + i * 4);
                        if (entryOffset === 0xffffffff) continue;
                        const valueOff = entriesStart + entryOffset;
                        if (valueOff + 4 > packageEnd) continue;
                        const entrySize = buf.readUInt16LE(valueOff);
                        const resValue = valueOff + entrySize;
                        if (resValue + 5 > packageEnd) continue;
                        values[i] = {
                            dataType: buf[resValue + 3],
                            data: buf.readUInt32LE(resValue + 4),
                        };
                    }
                    if (!byType.has(typeId)) byType.set(typeId, values);
                }
                p += childSize;
            }
            if (byType.size > 0) return { globalStrings, byType };
        }
        off += chunkSize;
    }
    return null;
}

function resolveLabel(resources, labelRef) {
    if (!resources || labelRef === 0) return null;
    const targetType = (labelRef >>> 16) & 0xff;
    const targetEntry = labelRef & 0xffff;
    const values = resources.byType.get(targetType);
    const value = values?.[targetEntry];
    if (!value) return null;
    if (value.dataType === 0x03 && value.data < resources.globalStrings.length) {
        return resources.globalStrings[value.data];
    }
    return null;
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
    } catch (error) {
        return null;
    }
}

// ──────────── APK Signing Block v2/v3 certificate extraction ─

function extractCertFromV2Block(buf, off) {
    const signerOff = off + 4;
    let p = signerOff + 4;
    const signedDataLen = buf.readUInt32LE(p);
    p += 4 + signedDataLen;
    // Signatures follow the signed data; the certificates are the second field of it.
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
            } catch (error) {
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

/**
 * Reads the APK at [apkPath]. Returns versionCode/versionName from the
 * manifest, file size and MD5, and the signing certificate DER MD5
 * (`signature` is null when no certificate can be found).
 */
function analyzeApk(apkPath) {
    const apkBuf = fs.readFileSync(apkPath);
    const { entries, cdOff } = zipEntries(apkBuf);
    const manifestEntry = entries.find((entry) => entry.name === 'AndroidManifest.xml');
    if (!manifestEntry) throw new Error('APK has no AndroidManifest.xml');
    const manifest = parseAndroidManifest(zipExtract(apkBuf, manifestEntry));
    const { versionCode, versionName } = manifest;
    if (!Number.isInteger(versionCode)) throw new Error('cannot read versionCode from AndroidManifest.xml');
    if (typeof versionName !== 'string') throw new Error('cannot read versionName from AndroidManifest.xml');
    let label = manifest.labelLiteral;
    if (!label && manifest.labelRef !== 0) {
        const resourcesEntry = entries.find((entry) => entry.name === 'resources.arsc');
        if (resourcesEntry) {
            try {
                label = resolveLabel(parseResources(zipExtract(apkBuf, resourcesEntry)), manifest.labelRef);
            } catch (error) {
                label = null;
            }
        }
    }

    let certDer = null;
    for (const extension of ['.RSA', '.DSA', '.EC']) {
        const entry = entries.find((item) => item.name.startsWith('META-INF/') && item.name.endsWith(extension));
        if (entry) {
            certDer = extractFirstCertFromPkcs7(zipExtract(apkBuf, entry));
            if (certDer) break;
        }
    }
    if (!certDer) certDer = extractSigningBlockCert(apkBuf, cdOff);

    return {
        versionCode,
        versionName,
        label: typeof label === 'string' && label !== '' ? label : null,
        size: apkBuf.length,
        md5: md5Hex(apkBuf),
        signature: certDer ? md5Hex(certDer) : null,
    };
}

module.exports = { analyzeApk };
