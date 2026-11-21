'use strict';

// Loads `<package>/config.json`. The file is the only configuration source:
// there are no command-line arguments. Relative paths in the config resolve
// against the config file's directory.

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
    stringArrayField,
    parseDownloadConfig,
    isSafeSegment,
} = require('./wire');

const CONFIG_FIELDS = [
    'listen',
    'publicUrl',
    'adminToken',
    'selfPackage',
    'download',
    'vpnPackages',
    'mitm',
    'dataDir',
    'apps',
];

const APP_FIELDS = ['apk', 'package', 'appId', 'name', 'rating'];

/**
 * Loads and validates the server config. Throws an Error with a message fit for
 * the operator's console; the runtime config has every path resolved.
 */
function loadConfig(configPath) {
    const absolutePath = path.resolve(configPath);
    if (!fs.existsSync(absolutePath) || !fs.statSync(absolutePath).isFile()) {
        throw new Error(`config file not found: ${absolutePath} (copy config.example.json to config.json and edit it)`);
    }
    let text;
    try {
        text = fs.readFileSync(absolutePath, 'utf8');
    } catch (error) {
        throw new Error(`cannot read ${absolutePath}: ${error.message}`);
    }
    let raw;
    try {
        raw = JSON.parse(text);
    } catch (error) {
        throw new Error(`invalid ${absolutePath}: ${error.message}`);
    }
    try {
        return parseConfig(raw, absolutePath);
    } catch (error) {
        if (error instanceof ValidationError) throw new Error(`invalid ${absolutePath}: ${error.message}`);
        throw error;
    }
}

function parseConfig(raw, absolutePath) {
    const baseDir = path.dirname(absolutePath);
    const object = expectObject(raw, 'config');
    expectKeys(object, CONFIG_FIELDS, 'config');

    const listenObject = expectObject(object.listen, 'config.listen');
    expectKeys(listenObject, ['host', 'port'], 'config.listen');
    const host = stringField(listenObject, 'host', 'config.listen');
    const port = integerField(listenObject, 'port', 'config.listen');
    if (port < 0 || port > 65535) fail('config.listen', 'field "port" must be between 0 and 65535');

    const publicUrl = stringField(object, 'publicUrl', 'config');
    let publicUrlObject;
    try {
        publicUrlObject = new URL(publicUrl);
    } catch {
        fail('config', `field "publicUrl" must be an absolute URL: ${publicUrl}`);
    }
    if (publicUrlObject.protocol !== 'http:' && publicUrlObject.protocol !== 'https:') {
        fail('config', `field "publicUrl" must be an http(s) URL: ${publicUrl}`);
    }

    const adminToken = stringField(object, 'adminToken', 'config');
    const selfPackage = stringField(object, 'selfPackage', 'config');
    const download = parseDownloadConfig(object.download, 'config.download');
    const vpnPackages = stringArrayField(object, 'vpnPackages', 'config');
    const dataDir = path.resolve(baseDir, stringField(object, 'dataDir', 'config'));
    const mitm = parseMitmConfig(object.mitm, baseDir);
    const apps = parseApps(object.apps, baseDir);

    return {
        configPath: absolutePath,
        listen: { host, port },
        publicUrl,
        adminToken,
        selfPackage,
        download,
        vpnPackages,
        mitm,
        dataDir,
        apps,
    };
}

function parseMitmConfig(value, baseDir) {
    const what = 'config.mitm';
    const object = expectObject(value, what);
    expectKeys(object, ['certs'], what);
    const certs = expectArray(object.certs, `${what}.certs`);
    return {
        certs: certs.map((cert, index) => {
            const certWhat = `${what}.certs[${index}]`;
            const certObject = expectObject(cert, certWhat);
            expectKeys(certObject, ['hostPattern', 'pemFile'], certWhat);
            const hostPattern = stringField(certObject, 'hostPattern', certWhat);
            const pemFile = path.resolve(baseDir, stringField(certObject, 'pemFile', certWhat));
            return { hostPattern, pem: readPem(pemFile, certWhat) };
        }),
    };
}

function readPem(pemFile, what) {
    let pem;
    try {
        pem = fs.readFileSync(pemFile, 'utf8');
    } catch (error) {
        fail(what, `cannot read pemFile ${pemFile}: ${error.message}`);
    }
    if (pem.trim() === '') fail(what, `pemFile ${pemFile} is empty`);
    return pem;
}

function parseApps(value, baseDir) {
    const what = 'config.apps';
    const entries = expectArray(value, what);
    return entries.map((entry, index) => {
        const entryWhat = `${what}[${index}]`;
        const entryObject = expectObject(entry, entryWhat);
        expectKeys(entryObject, APP_FIELDS, entryWhat);
        const apk = path.resolve(baseDir, stringField(entryObject, 'apk', entryWhat));
        const packageName = stringField(entryObject, 'package', entryWhat);
        if (!isSafeSegment(packageName)) fail(entryWhat, `invalid package name: ${packageName}`);
        const appId = integerField(entryObject, 'appId', entryWhat, { min: 0 });
        const name = stringField(entryObject, 'name', entryWhat);
        const rating = integerField(entryObject, 'rating', entryWhat, { min: 0 });
        return { apk, package: packageName, appId, name, rating };
    });
}

module.exports = { loadConfig };
