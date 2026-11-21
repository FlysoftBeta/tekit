'use strict';

// HTTP API: device registration, bootstrap/config, catalog/APK download and the
// admin API. Handlers throw AppError; the server renders it as strict JSON.

const crypto = require('node:crypto');
const fs = require('node:fs');
const http = require('node:http');
const path = require('node:path');
const { Transform } = require('node:stream');
const { pipeline } = require('node:stream/promises');

const { AppError, badRequest, unauthorized, forbidden, notFound } = require('./errors');
const Http = require('./http');
const Wire = require('./wire');

const SIGNATURE_MD5 = /^[0-9a-f]{32}$/;

/** Creates the HTTP server; the caller chooses where and when it listens. */
function createServer({ config, store }) {
    const context = { config, store };
    const server = http.createServer((req, res) => {
        // Errors after the response started (client abort during an APK stream)
        // must not become unhandled 'error' events.
        req.on('error', () => {});
        res.on('error', () => {});
        handleRequest(context, req, res);
    });
    return server;
}

async function handleRequest(context, req, res) {
    try {
        await route(context, req, res);
    } catch (error) {
        sendFailure(res, error);
    }
}

function sendFailure(res, error) {
    if (res.headersSent) {
        res.destroy();
        return;
    }
    try {
        if (error instanceof AppError) {
            Http.sendError(res, error.status, error.code, error.message);
        } else {
            console.error(error instanceof Error ? (error.stack ?? error.message) : String(error));
            Http.sendError(res, 500, 'INTERNAL', error instanceof Error ? error.message : 'internal error');
        }
    } catch {
        res.destroy();
    }
}

async function route(context, req, res) {
    const target = Http.requestTarget(req);
    const segments = Http.pathSegments(target.rawPath);
    if (segments.length < 2 || segments[0] !== 'api' || segments[1] !== 'v1') throw notFound('not found');
    const rest = segments.slice(2);
    const method = req.method;

    if (method === 'GET' && matches(rest, ['health'])) return health(res);
    if (method === 'POST' && matches(rest, ['devices'])) return register(context, req, res);
    if (method === 'GET' && matches(rest, ['devices', null, 'bootstrap'])) {
        return bootstrap(context, req, res, rest[1]);
    }
    if (method === 'GET' && matches(rest, ['devices', null, 'config'])) {
        return deviceConfig(context, req, res, rest[1]);
    }
    if (method === 'GET' && matches(rest, ['catalog'])) return catalog(context, req, res);
    if (method === 'GET' && matches(rest, ['catalog', null, 'apk'])) return apk(context, req, res, rest[1]);
    if (rest[0] === 'admin') return admin(context, req, res, rest.slice(1));
    throw notFound('not found');
}

function matches(segments, pattern) {
    if (segments.length !== pattern.length) return false;
    return pattern.every((expected, index) => expected === null || segments[index] === expected);
}

function health(res) {
    Http.sendJson(res, 200, { version: 1 });
}

async function register(context, req, res) {
    const params = await Http.readJson(req, Wire.parseRegisterDeviceParams);
    Http.requireSafeSegment(params.serial, 'serial');
    Http.sendJson(res, 200, context.store.register(params, context.config.publicUrl));
}

function deviceConfig(context, req, res, serial) {
    const device = authorizeDevice(context, req, serial);
    Http.sendJson(res, 200, effectiveConfig(context.config, device));
}

function bootstrap(context, req, res, serial) {
    const device = authorizeDevice(context, req, serial);
    const config = effectiveConfig(context.config, device);
    const self = context.store.latest(config.selfPackage);
    if (self === undefined) throw notFound(`package ${config.selfPackage} is not in the catalog`);
    Http.sendJson(res, 200, { config, selfApp: toMdmApp(config, self) });
}

function catalog(context, req, res) {
    requireDeviceToken(context, req);
    Http.sendJson(res, 200, context.store.catalog());
}

function apk(context, req, res, packageName) {
    requireDeviceToken(context, req);
    Http.requireSafeSegment(packageName, 'package name');
    const app = context.store.latest(packageName);
    if (app === undefined) throw notFound(`package ${packageName} is not in the catalog`);
    const filePath = context.store.apkPath(packageName, app.versionCode);
    if (!fs.existsSync(filePath)) throw notFound(`APK file for package ${packageName} is missing`);
    Http.sendFile(res, filePath);
}

async function admin(context, req, res, rest) {
    requireAdmin(req, context.config);
    const method = req.method;
    if (method === 'GET' && matches(rest, ['apps'])) {
        Http.sendJson(res, 200, context.store.catalog());
        return;
    }
    if (method === 'PUT' && rest.length === 4 && rest[0] === 'apps') {
        await uploadApk(context, req, res, rest[1], rest[2], rest[3]);
        return;
    }
    if (method === 'DELETE' && rest.length === 2 && rest[0] === 'apps') {
        deleteApp(context, res, rest[1]);
        return;
    }
    if (method === 'GET' && matches(rest, ['devices'])) {
        Http.sendJson(res, 200, context.store.devices());
        return;
    }
    if (method === 'PUT' && rest.length === 3 && rest[0] === 'devices' && rest[2] === 'config') {
        await setDeviceConfig(context, req, res, rest[1]);
        return;
    }
    if (method === 'DELETE' && rest.length === 2 && rest[0] === 'devices') {
        deleteDevice(context, res, rest[1]);
        return;
    }
    throw notFound('not found');
}

async function uploadApk(context, req, res, packageName, versionCodeText, versionName) {
    Http.requireSafeSegment(packageName, 'package name');
    if (!/^\d+$/.test(versionCodeText)) throw badRequest(`invalid version code: ${versionCodeText}`);
    const versionCode = Number(versionCodeText);
    if (!Number.isSafeInteger(versionCode)) throw badRequest(`invalid version code: ${versionCodeText}`);
    if (versionName === '') throw badRequest('empty version name');
    const params = Http.queryParams(Http.requestTarget(req).rawQuery);
    const appId = Http.queryInt(params, 'appId');
    if (appId < 0) throw badRequest(`invalid appId: ${appId}`);
    const rating = Http.queryInt(params, 'rating');
    if (rating < 0) throw badRequest(`invalid rating: ${rating}`);
    const signature = Http.requireQuery(params, 'signature').toLowerCase();
    if (!SIGNATURE_MD5.test(signature)) throw badRequest('signature must be the hex MD5 of the signing certificate');
    const name = Http.requireQuery(params, 'name');
    const metadata = { appId, name, versionCode, versionName, rating, signature };

    const directory = context.store.apkDir(packageName);
    const tmpPath = path.join(directory, `upload-${process.pid}-${crypto.randomBytes(8).toString('hex')}.tmp`);
    const hash = crypto.createHash('md5');
    let size = 0;
    try {
        const counter = new Transform({
            transform(chunk, encoding, callback) {
                size += chunk.length;
                hash.update(chunk);
                callback(null, chunk);
            },
        });
        await pipeline(req, counter, fs.createWriteStream(tmpPath));
        if (size === 0) throw badRequest('APK body is empty');
        Http.sendJson(res, 200, context.store.registerUpload(packageName, metadata, tmpPath, size, hash.digest('hex')));
    } finally {
        fs.rmSync(tmpPath, { force: true });
    }
}

function deleteApp(context, res, packageName) {
    Http.requireSafeSegment(packageName, 'package name');
    if (!context.store.deletePackage(packageName)) throw notFound(`package ${packageName} is not in the catalog`);
    Http.sendNoContent(res, 204);
}

async function setDeviceConfig(context, req, res, serial) {
    Http.requireSafeSegment(serial, 'serial');
    const override = await Http.readJson(req, Wire.parseDeviceConfig);
    if (!context.store.setDeviceConfig(serial, override)) throw notFound(`unknown device ${serial}`);
    Http.sendJson(res, 200, override);
}

function deleteDevice(context, res, serial) {
    Http.requireSafeSegment(serial, 'serial');
    if (!context.store.deleteDevice(serial)) throw notFound(`unknown device ${serial}`);
    Http.sendNoContent(res, 204);
}

function authorizeDevice(context, req, serial) {
    Http.requireSafeSegment(serial, 'serial');
    const token = Http.bearerToken(req);
    const device = context.store.deviceByToken(token);
    if (device === undefined) throw unauthorized('unknown device token');
    if (device.info.serial !== serial) throw forbidden(`token does not belong to device ${serial}`);
    return device;
}

function requireDeviceToken(context, req) {
    const token = Http.bearerToken(req);
    if (context.store.deviceByToken(token) === undefined) throw unauthorized('unknown device token');
}

function requireAdmin(req, config) {
    const token = Http.bearerToken(req);
    const actual = Buffer.from(token, 'utf8');
    const expected = Buffer.from(config.adminToken, 'utf8');
    if (actual.length !== expected.length || !crypto.timingSafeEqual(actual, expected)) {
        throw unauthorized('invalid admin token');
    }
}

/** The device override when the admin set one, the config defaults otherwise. */
function effectiveConfig(config, device) {
    if (device.config !== null) return device.config;
    return {
        serverUrl: config.publicUrl,
        token: device.token,
        selfPackage: config.selfPackage,
        download: config.download,
        mitm: config.mitm,
        vpnPackages: config.vpnPackages,
    };
}

function toMdmApp(config, app) {
    return {
        appId: app.appId,
        name: app.name,
        packageName: config.selfPackage,
        downloadUrl: `${config.download.scheme}://${config.download.host}${config.download.pathPrefix}${app.md5}.apk`,
        versionCode: app.versionCode,
        versionName: app.versionName,
        size: app.size,
        rating: app.rating,
        signature: app.signature,
        md5: app.md5,
    };
}

module.exports = { createServer };
