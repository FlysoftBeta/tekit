'use strict';

// The data directory is the only state: `catalog.json`,
// `apps/<package>/<versionCode>.apk` and `devices/<serial>.json`. The store
// keeps everything in memory after being created and rewrites the affected
// file atomically on every mutation. All mutations are synchronous, so no
// interleaving is possible inside a handler.

const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');

const {
    ValidationError,
    fail,
    expectObject,
    expectArray,
    expectKeys,
    stringField,
    integerField,
    parseDeviceConfig,
    isSafeSegment,
} = require('./wire');

const HEX_DIGITS = '0123456789abcdef';

function toHex(bytes) {
    let text = '';
    for (const byte of bytes) text += HEX_DIGITS[byte >> 4] + HEX_DIGITS[byte & 0x0f];
    return text;
}

function randomToken() {
    return toHex(crypto.randomBytes(24));
}

/** Replaces [filePath] with [text] without exposing a partially written file. */
function writeAtomically(filePath, text) {
    const directory = path.dirname(filePath);
    fs.mkdirSync(directory, { recursive: true });
    const tmp = path.join(directory, `.${path.basename(filePath)}.${process.pid}.${randomToken().slice(0, 12)}.tmp`);
    try {
        fs.writeFileSync(tmp, text, 'utf8');
        fs.renameSync(tmp, filePath);
    } finally {
        fs.rmSync(tmp, { force: true });
    }
}

/** Copies [source] to [target] through a sibling temp file. */
function copyAtomically(source, target) {
    const directory = path.dirname(target);
    fs.mkdirSync(directory, { recursive: true });
    const tmp = path.join(directory, `.${path.basename(target)}.${process.pid}.${randomToken().slice(0, 12)}.tmp`);
    try {
        fs.copyFileSync(source, tmp);
        fs.renameSync(tmp, target);
    } finally {
        fs.rmSync(tmp, { force: true });
    }
}

function readJsonFile(filePath) {
    let text;
    try {
        text = fs.readFileSync(filePath, 'utf8');
    } catch (error) {
        throw new Error(`cannot read ${filePath}: ${error.message}`);
    }
    try {
        return JSON.parse(text);
    } catch (error) {
        throw new Error(`invalid ${filePath}: ${error.message}`);
    }
}

// ────────────────────── persisted JSON shapes ──────────────────────

function storedAppJson(app) {
    return {
        appId: app.appId,
        name: app.name,
        versionCode: app.versionCode,
        versionName: app.versionName,
        size: app.size,
        rating: app.rating,
        signature: app.signature,
        md5: app.md5,
    };
}

function parseStoredApp(value, what) {
    const object = expectObject(value, what);
    expectKeys(object, ['appId', 'name', 'versionCode', 'versionName', 'size', 'rating', 'signature', 'md5'], what);
    return {
        appId: integerField(object, 'appId', what, { min: 0 }),
        name: stringField(object, 'name', what),
        versionCode: integerField(object, 'versionCode', what, { min: 0 }),
        versionName: stringField(object, 'versionName', what),
        size: integerField(object, 'size', what, { min: 0 }),
        rating: integerField(object, 'rating', what, { min: 0 }),
        signature: stringField(object, 'signature', what),
        md5: stringField(object, 'md5', what),
    };
}

function parseCatalogFile(value, what) {
    const object = expectObject(value, what);
    expectKeys(object, ['packages'], what);
    const packagesObject = expectObject(object.packages, `${what}.packages`);
    const packages = new Map();
    for (const [packageName, versions] of Object.entries(packagesObject)) {
        const packageWhat = `${what}.packages.${packageName}`;
        if (!isSafeSegment(packageName)) fail(packageWhat, 'invalid package name');
        const list = expectArray(versions, packageWhat);
        const byVersion = new Map();
        for (let index = 0; index < list.length; index++) {
            const app = parseStoredApp(list[index], `${packageWhat}[${index}]`);
            if (byVersion.has(app.versionCode)) fail(packageWhat, `duplicate versionCode ${app.versionCode}`);
            byVersion.set(app.versionCode, app);
        }
        packages.set(packageName, byVersion);
    }
    return packages;
}

function parseStoredDevice(value, what) {
    const object = expectObject(value, what);
    expectKeys(object, ['info', 'token', 'config'], what);
    const infoObject = expectObject(object.info, `${what}.info`);
    expectKeys(infoObject, ['serial', 'model', 'manufacturer', 'sdkInt'], `${what}.info`);
    const serial = stringField(infoObject, 'serial', `${what}.info`);
    if (!isSafeSegment(serial)) fail(`${what}.info`, `invalid serial: ${serial}`);
    const info = {
        serial,
        model: stringField(infoObject, 'model', `${what}.info`, { allowEmpty: true }),
        manufacturer: stringField(infoObject, 'manufacturer', `${what}.info`, { allowEmpty: true }),
        sdkInt: integerField(infoObject, 'sdkInt', `${what}.info`, { min: 0 }),
    };
    const token = stringField(object, 'token', what);
    const config = object.config === null ? null : parseDeviceConfig(object.config);
    return { info, token, config };
}

// ───────────────────────────── store ─────────────────────────────

class Store {
    constructor(dataDir) {
        this.dataDir = dataDir;
        this.appsDir = path.join(dataDir, 'apps');
        this.devicesDir = path.join(dataDir, 'devices');
        this.catalogPath = path.join(dataDir, 'catalog.json');

        this.packages = new Map();
        this.devicesBySerial = new Map();
        this.serialByToken = new Map();

        fs.mkdirSync(this.appsDir, { recursive: true });
        fs.mkdirSync(this.devicesDir, { recursive: true });
        this.loadCatalog();
        this.loadDevices();
    }

    loadCatalog() {
        if (!fs.existsSync(this.catalogPath)) return;
        let packages;
        try {
            packages = parseCatalogFile(readJsonFile(this.catalogPath), 'catalog');
        } catch (error) {
            if (error instanceof ValidationError) throw new Error(`invalid ${this.catalogPath}: ${error.message}`);
            throw error;
        }
        this.packages = packages;
    }

    loadDevices() {
        for (const fileName of fs.readdirSync(this.devicesDir)) {
            if (!fileName.endsWith('.json')) continue;
            const filePath = path.join(this.devicesDir, fileName);
            let device;
            try {
                device = parseStoredDevice(readJsonFile(filePath), 'device');
            } catch (error) {
                if (error instanceof ValidationError) throw new Error(`invalid ${filePath}: ${error.message}`);
                throw error;
            }
            const serial = device.info.serial;
            if (`${serial}.json` !== fileName) throw new Error(`invalid ${filePath}: device serial is ${serial}`);
            if (this.devicesBySerial.has(serial)) throw new Error(`invalid ${filePath}: duplicate device ${serial}`);
            if (this.serialByToken.has(device.token)) throw new Error(`invalid ${filePath}: duplicate device token`);
            this.devicesBySerial.set(serial, device);
            this.serialByToken.set(device.token, serial);
        }
    }

    apkPath(packageName, versionCode) {
        if (!isSafeSegment(packageName)) throw new Error(`invalid package name: ${packageName}`);
        return path.join(this.appsDir, packageName, `${versionCode}.apk`);
    }

    /** Creates and returns the package directory that receives one APK upload. */
    apkDir(packageName) {
        if (!isSafeSegment(packageName)) throw new Error(`invalid package name: ${packageName}`);
        const directory = path.join(this.appsDir, packageName);
        fs.mkdirSync(directory, { recursive: true });
        return directory;
    }

    /** The highest version of [packageName], or undefined when the package is unknown. */
    latest(packageName) {
        const versions = this.packages.get(packageName);
        if (versions === undefined) return undefined;
        let latest;
        for (const app of versions.values()) {
            if (latest === undefined || app.versionCode > latest.versionCode) latest = app;
        }
        return latest;
    }

    /** Highest version of every package, ordered by package name. */
    catalog() {
        const apps = [];
        for (const packageName of [...this.packages.keys()].sort()) {
            const app = this.latest(packageName);
            if (app !== undefined) apps.push(toCatalogApp(packageName, app));
        }
        return { apps };
    }

    /** Registers a device; an existing serial keeps the token it got first. */
    register(params, serverUrl) {
        const existing = this.devicesBySerial.get(params.serial);
        if (existing !== undefined) {
            return { serial: existing.info.serial, token: existing.token, serverUrl };
        }
        const device = {
            info: {
                serial: params.serial,
                model: params.model,
                manufacturer: params.manufacturer,
                sdkInt: params.sdkInt,
            },
            token: randomToken(),
            config: null,
        };
        this.devicesBySerial.set(device.info.serial, device);
        this.serialByToken.set(device.token, device.info.serial);
        this.saveDevice(device);
        return { serial: device.info.serial, token: device.token, serverUrl };
    }

    deviceByToken(token) {
        const serial = this.serialByToken.get(token);
        if (serial === undefined) return undefined;
        return this.devicesBySerial.get(serial);
    }

    device(serial) {
        return this.devicesBySerial.get(serial);
    }

    devices() {
        return [...this.devicesBySerial.values()]
            .sort((left, right) => left.info.serial.localeCompare(right.info.serial))
            .map((device) => ({
                serial: device.info.serial,
                model: device.info.model,
                manufacturer: device.info.manufacturer,
                sdkInt: device.info.sdkInt,
                token: device.token,
                config: device.config,
            }));
    }

    setDeviceConfig(serial, config) {
        const device = this.devicesBySerial.get(serial);
        if (device === undefined) return false;
        const updated = { info: device.info, token: device.token, config };
        this.devicesBySerial.set(serial, updated);
        this.saveDevice(updated);
        return true;
    }

    deleteDevice(serial) {
        const device = this.devicesBySerial.get(serial);
        if (device === undefined) return false;
        this.devicesBySerial.delete(serial);
        this.serialByToken.delete(device.token);
        fs.rmSync(this.devicePath(serial), { force: true });
        return true;
    }

    /** Copies one APK from a configured path into the catalog and registers its version. */
    importApp(entry, analysis) {
        const target = this.apkPath(entry.package, analysis.versionCode);
        const existing = this.packages.get(entry.package)?.get(analysis.versionCode);
        const fileMatches = fs.existsSync(target) && fs.statSync(target).size === analysis.size;
        if (existing?.md5 !== analysis.md5 || !fileMatches) {
            if (path.resolve(target) !== path.resolve(entry.apk)) copyAtomically(entry.apk, target);
        }
        const stored = {
            appId: entry.appId,
            name: entry.name,
            versionCode: analysis.versionCode,
            versionName: analysis.versionName,
            size: analysis.size,
            rating: entry.rating,
            signature: analysis.signature,
            md5: analysis.md5,
        };
        this.setStoredApp(entry.package, stored);
        this.saveCatalog();
        return toCatalogApp(entry.package, stored);
    }

    /** Moves an uploaded APK into the catalog; [tmpPath] must be inside the package directory. */
    registerUpload(packageName, metadata, tmpPath, size, md5) {
        fs.renameSync(tmpPath, this.apkPath(packageName, metadata.versionCode));
        const stored = {
            appId: metadata.appId,
            name: metadata.name,
            versionCode: metadata.versionCode,
            versionName: metadata.versionName,
            size,
            rating: metadata.rating,
            signature: metadata.signature,
            md5,
        };
        this.setStoredApp(packageName, stored);
        this.saveCatalog();
        return toCatalogApp(packageName, stored);
    }

    deletePackage(packageName) {
        if (!this.packages.delete(packageName)) return false;
        this.saveCatalog();
        fs.rmSync(path.join(this.appsDir, packageName), { recursive: true, force: true });
        return true;
    }

    setStoredApp(packageName, stored) {
        let versions = this.packages.get(packageName);
        if (versions === undefined) {
            versions = new Map();
            this.packages.set(packageName, versions);
        }
        versions.set(stored.versionCode, stored);
    }

    saveCatalog() {
        const packages = {};
        for (const packageName of [...this.packages.keys()].sort()) {
            packages[packageName] = [...this.packages.get(packageName).values()]
                .sort((left, right) => left.versionCode - right.versionCode)
                .map(storedAppJson);
        }
        writeAtomically(this.catalogPath, `${JSON.stringify({ packages }, null, 2)}\n`);
    }

    saveDevice(device) {
        writeAtomically(
            this.devicePath(device.info.serial),
            `${JSON.stringify(
                {
                    info: {
                        serial: device.info.serial,
                        model: device.info.model,
                        manufacturer: device.info.manufacturer,
                        sdkInt: device.info.sdkInt,
                    },
                    token: device.token,
                    config: device.config,
                },
                null,
                2,
            )}\n`,
        );
    }

    devicePath(serial) {
        return path.join(this.devicesDir, `${serial}.json`);
    }
}

function toCatalogApp(packageName, app) {
    return {
        appId: app.appId,
        name: app.name,
        packageName,
        versionCode: app.versionCode,
        versionName: app.versionName,
        size: app.size,
        rating: app.rating,
        signature: app.signature,
        md5: app.md5,
    };
}

module.exports = { Store };
