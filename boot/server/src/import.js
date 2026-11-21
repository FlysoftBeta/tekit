'use strict';

// Imports the APKs listed in config.apps into the store on startup. The
// analyzer is injectable so tests can feed metadata without a real signed APK.

const { analyzeApk } = require('./apk');

const MD5_HEX = /^[0-9a-f]{32}$/;

/**
 * Analyzes every configured APK and imports it into [store]. Throws a startup
 * error when an APK is missing, malformed or unsigned.
 */
function importApps(store, apps, { analyze = analyzeApk, log = console.log } = {}) {
    for (const entry of apps) {
        let analysis;
        try {
            analysis = analyze(entry.apk);
        } catch (error) {
            throw new Error(`cannot analyze ${entry.apk}: ${error.message}`);
        }
        if (!Number.isSafeInteger(analysis.versionCode) || analysis.versionCode < 0) {
            throw new Error(`${entry.apk}: invalid versionCode`);
        }
        if (typeof analysis.versionName !== 'string' || analysis.versionName === '') {
            throw new Error(`${entry.apk}: invalid versionName`);
        }
        if (!Number.isSafeInteger(analysis.size) || analysis.size <= 0) {
            throw new Error(`${entry.apk}: invalid size`);
        }
        if (typeof analysis.md5 !== 'string' || !MD5_HEX.test(analysis.md5)) {
            throw new Error(`${entry.apk}: invalid md5`);
        }
        if (typeof analysis.signature !== 'string' || !MD5_HEX.test(analysis.signature)) {
            throw new Error(`${entry.apk}: cannot read the APK signing certificate; is the APK signed?`);
        }
        store.importApp(entry, analysis);
        log(`imported ${entry.package} ${analysis.versionName} (${analysis.versionCode}) from ${entry.apk}`);
    }
}

module.exports = { importApps };
