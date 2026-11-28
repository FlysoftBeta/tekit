'use strict';

// The catalog lives in memory only. The data directory is
// just the input for app items: `server/apps/<package>/*.apk` is scanned at
// startup; no database or snapshot is written back.

const fs = require('node:fs');
const path = require('node:path');

const { scanApps } = require('./scan');

class Store {
    constructor(dataDir, { analyze } = {}) {
        this.dataDir = dataDir;
        this.appsDir = path.join(dataDir, 'apps');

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
