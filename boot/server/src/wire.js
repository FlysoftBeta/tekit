'use strict';

// Strict JSON shapes. Every wire object rejects unknown fields and requires
// every field; values are type-checked and, where it matters, non-empty.

/** A wire-shape violation; the HTTP layer maps it to 400 BAD_REQUEST. */
class ValidationError extends Error {
    constructor(message) {
        super(message);
        this.name = 'ValidationError';
    }
}

// Package names and serials become file names inside the data directory.
const SAFE_SEGMENT = /^[A-Za-z0-9._-]+$/;

function isSafeSegment(value) {
    return SAFE_SEGMENT.test(value) && value !== '.' && value !== '..';
}

function fail(what, message) {
    throw new ValidationError(`${what}: ${message}`);
}

function expectObject(value, what) {
    if (value === null || typeof value !== 'object' || Array.isArray(value)) {
        fail(what, 'must be a JSON object');
    }
    return value;
}

function expectArray(value, what) {
    if (!Array.isArray(value)) fail(what, 'must be a JSON array');
    return value;
}

/** Rejects unknown fields and requires every field in [fields]. */
function expectKeys(value, fields, what) {
    for (const key of Object.keys(value)) {
        if (!fields.includes(key)) fail(what, `unknown field "${key}"`);
    }
    for (const key of fields) {
        if (!Object.hasOwn(value, key)) fail(what, `missing field "${key}"`);
    }
}

function stringField(object, key, what, { allowEmpty = false } = {}) {
    const value = object[key];
    if (typeof value !== 'string') fail(what, `field "${key}" must be a string`);
    if (!allowEmpty && value === '') fail(what, `field "${key}" must not be empty`);
    return value;
}

function integerField(object, key, what, { min } = {}) {
    const value = object[key];
    if (typeof value !== 'number' || !Number.isSafeInteger(value)) {
        fail(what, `field "${key}" must be an integer`);
    }
    if (min !== undefined && value < min) fail(what, `field "${key}" must be >= ${min}`);
    return value;
}

function stringArrayField(object, key, what) {
    const values = expectArray(object[key], `${what}.${key}`);
    return values.map((value, index) => {
        if (typeof value !== 'string' || value === '') {
            fail(`${what}.${key}[${index}]`, 'must be a non-empty string');
        }
        return value;
    });
}

function parseDownloadConfig(value, what = 'download') {
    const object = expectObject(value, what);
    expectKeys(object, ['scheme', 'host', 'pathPrefix'], what);
    return {
        scheme: stringField(object, 'scheme', what),
        host: stringField(object, 'host', what),
        // An empty prefix is a valid download URL; the scheme and host are not.
        pathPrefix: stringField(object, 'pathPrefix', what, { allowEmpty: true }),
    };
}

function parseMitmCert(value, what) {
    const object = expectObject(value, what);
    expectKeys(object, ['hostPattern', 'pem'], what);
    return {
        hostPattern: stringField(object, 'hostPattern', what),
        pem: stringField(object, 'pem', what),
    };
}

function parseMitmConfig(value, what = 'mitm') {
    const object = expectObject(value, what);
    expectKeys(object, ['certs'], what);
    const certs = expectArray(object.certs, `${what}.certs`);
    return { certs: certs.map((cert, index) => parseMitmCert(cert, `${what}.certs[${index}]`)) };
}

/** Body of `POST /api/v1/devices`. */
function parseRegisterDeviceParams(value) {
    const what = 'device registration';
    const object = expectObject(value, what);
    expectKeys(object, ['serial', 'model', 'manufacturer', 'sdkInt'], what);
    return {
        serial: stringField(object, 'serial', what),
        model: stringField(object, 'model', what, { allowEmpty: true }),
        manufacturer: stringField(object, 'manufacturer', what, { allowEmpty: true }),
        sdkInt: integerField(object, 'sdkInt', what, { min: 0 }),
    };
}

/** The wire `DeviceConfig`, used in bootstrap/config responses and admin overrides. */
function parseDeviceConfig(value) {
    const what = 'device config';
    const object = expectObject(value, what);
    expectKeys(object, ['serverUrl', 'token', 'selfPackage', 'download', 'mitm', 'vpnPackages'], what);
    return {
        serverUrl: stringField(object, 'serverUrl', what),
        token: stringField(object, 'token', what),
        selfPackage: stringField(object, 'selfPackage', what),
        download: parseDownloadConfig(object.download, `${what}.download`),
        mitm: parseMitmConfig(object.mitm, `${what}.mitm`),
        vpnPackages: stringArrayField(object, 'vpnPackages', what),
    };
}

module.exports = {
    ValidationError,
    fail,
    expectObject,
    expectArray,
    expectKeys,
    stringField,
    integerField,
    stringArrayField,
    parseDownloadConfig,
    parseRegisterDeviceParams,
    parseDeviceConfig,
    isSafeSegment,
};
