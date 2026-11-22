'use strict';

// The data directory is the only state: `apps/<package>/` is scanned into the
// catalog, `devices/<serial>.json` holds registered devices. `catalog.json` is
// a derived snapshot written back for inspection; it is never read, because the
// APK files are authoritative. All mutations are synchronous, so no
// interleaving is possible inside a handler.

const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');

const { scanApps } = require('./scan');
const { ValidationError, fail, expectObject, expectKeys, stringField, integerField, isSafeSegment } = require('./wire');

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

function parseStoredDevice(value, what) {
    const object = expectObject(value, what);
    expectKeys(object, ['info', 'token'], what);
    const infoObject = expectObject(object.info, `${what}.info`);
    expectKeys(infoObject, ['serial', 'model', 'manufacturer', 'sdkInt'], `${what}.info`);
    const serial = stringField(infoObject, 'serial', `${what}.info`);
    if (!isSafeSegment(serial)) fail(`${what}.info`, `invalid serial: ${serial}`);
    return {
        info: {
            serial,
            model: stringField(infoObject, 'model', `${what}.info`, { allowEmpty: true }),
            manufacturer: stringField(infoObject, 'manufacturer', `${what}.info`, { allowEmpty: true }),
            sdkInt: integerField(infoObject, 'sdkInt', `${what}.info`, { min: 0 }),
        },
        token: stringField(object, 'token', what),
    };
}

class Store {
    constructor(dataDir, { analyze } = {}) {
        this.dataDir = dataDir;
        this.appsDir = path.join(dataDir, 'apps');
        this.devicesDir = path.join(dataDir, 'devices');
        this.catalogPath = path.join(dataDir, 'catalog.json');

        this.devicesBySerial = new Map();
        this.serialByToken = new Map();

        fs.mkdirSync(this.appsDir, { recursive: true });
        fs.mkdirSync(this.devicesDir, { recursive: true });
        this.packages = scanApps(this.appsDir, { analyze });
        this.loadDevices();
        this.saveCatalog();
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
        const filePath = path.join(this.devicesDir, `${device.info.serial}.json`);
        writeAtomically(filePath, `${JSON.stringify({ info: device.info, token: device.token }, null, 2)}\n`);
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
