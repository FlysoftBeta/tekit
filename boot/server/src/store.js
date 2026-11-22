'use strict';

// The catalog and registered devices live in memory only. The data directory is
// just the input for app items: `server/apps/<package>/*.apk` is scanned at
// startup; no database or snapshot is written back.

const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');

const { scanApps } = require('./scan');
const { isSafeSegment } = require('./wire');

const HEX_DIGITS = '0123456789abcdef';

function toHex(bytes) {
    let text = '';
    for (const byte of bytes) text += HEX_DIGITS[byte >> 4] + HEX_DIGITS[byte & 0x0f];
    return text;
}

function randomToken() {
    return toHex(crypto.randomBytes(24));
}

class Store {
    constructor(dataDir, { analyze } = {}) {
        this.dataDir = dataDir;
        this.appsDir = path.join(dataDir, 'apps');

        this.devicesBySerial = new Map();
        this.serialByToken = new Map();

        fs.mkdirSync(this.appsDir, { recursive: true });
        this.packages = scanApps(this.appsDir, { analyze });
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
        if (!isSafeSegment(params.serial)) {
            throw new Error(`invalid serial: ${params.serial}`);
        }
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
        return { serial: device.info.serial, token: device.token, serverUrl };
    }

    deviceByToken(token) {
        const serial = this.serialByToken.get(token);
        if (serial === undefined) return undefined;
        return this.devicesBySerial.get(serial);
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
