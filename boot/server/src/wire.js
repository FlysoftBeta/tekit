'use strict';

// Strict JSON shapes shared by the config, the data directory and the wire.
// Every object rejects unknown fields and requires every field; values are
// type-checked and, where it matters, non-empty.

/** A shape violation; the HTTP layer maps it to 400 BAD_REQUEST. */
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

module.exports = {
    ValidationError,
    fail,
    expectObject,
    expectKeys,
    stringField,
    integerField,
    parseRegisterDeviceParams,
    isSafeSegment,
};
