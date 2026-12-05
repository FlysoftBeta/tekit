'use strict';

// The only configuration source is `<data>/config/catalog.json`. The config
// file's grandparent is the data root and catalog state lives in
// `<data>/catalog`. There are no command-line arguments.

const fs = require('node:fs');
const path = require('node:path');

const { ValidationError, fail, expectObject, expectKeys, stringField, integerField } = require('./wire');

const CONFIG_RELATIVE_PATH = path.join('data', 'config', 'catalog.json');
const CONFIG_FIELDS = ['listen', 'publicUrl'];
const LISTEN_FIELDS = ['host', 'port'];

/** Candidate config paths in search order; __dirname is `<package>/src`. */
function configCandidates({ cwd = process.cwd(), dirname = __dirname } = {}) {
    return [
        path.resolve(cwd, CONFIG_RELATIVE_PATH),
        path.resolve(dirname, '..', '..', '..', CONFIG_RELATIVE_PATH),
        path.resolve(dirname, '..', '..', CONFIG_RELATIVE_PATH),
    ];
}

function findConfigFile(options) {
    const candidates = configCandidates(options);
    for (const candidate of candidates) {
        if (isFile(candidate)) return candidate;
    }
    throw new Error(`config file not found; looked for:\n  ${candidates.join('\n  ')}`);
}

function loadConfigFromSearch(options) {
    return loadConfig(findConfigFile(options));
}

/**
 * Loads and validates a server config. Throws an Error with a message fit for
 * the operator's console; the runtime config has every path resolved.
 */
function loadConfig(configPath) {
    const absolutePath = path.resolve(configPath);
    if (!isFile(absolutePath)) throw new Error(`config file not found: ${absolutePath}`);
    let text;
    try {
        text = fs.readFileSync(absolutePath, 'utf8');
    } catch (error) {
        throw new Error(`cannot read ${absolutePath}: ${error.message}`);
    }
    let raw;
    try {
        raw = JSON.parse(stripBom(text));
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
    const object = expectObject(raw, 'config');
    expectKeys(object, CONFIG_FIELDS, 'config');

    const listenObject = expectObject(object.listen, 'config.listen');
    expectKeys(listenObject, LISTEN_FIELDS, 'config.listen');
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

    const dataRoot = path.dirname(path.dirname(absolutePath));
    return {
        configPath: absolutePath,
        dataRoot,
        dataDir: path.join(dataRoot, 'catalog'),
        listen: { host, port },
        publicUrl,
    };
}

/** False only when nothing is there; an unreadable path is an error worth seeing. */
function isFile(filePath) {
    try {
        return fs.statSync(filePath).isFile();
    } catch (error) {
        if (error.code === 'ENOENT' || error.code === 'ENOTDIR') return false;
        throw error;
    }
}

// Windows editors may prepend a UTF-8 BOM; it is an encoding artifact, not JSON.
function stripBom(text) {
    return text.charCodeAt(0) === 0xfeff ? text.slice(1) : text;
}

module.exports = { configCandidates, findConfigFile, loadConfig, loadConfigFromSearch };
