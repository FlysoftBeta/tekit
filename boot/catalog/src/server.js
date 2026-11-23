'use strict';

// HTTP API: device registration, bootstrap/device configuration and the app
// catalog with APK downloads. Handlers throw AppError; the server renders it as
// strict JSON.

const fs = require('node:fs');
const http = require('node:http');
const path = require('node:path');

const { DOWNLOAD, MITM, SELF_PACKAGE, VPN_PACKAGES, selfAppDownloadUrl } = require('./constants');
const { AppError, unauthorized, forbidden, notFound } = require('./errors');
const Http = require('./http');
const Wire = require('./wire');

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
    res.on('finish', () => {
        if (res.statusCode >= 400) {
            console.error(`${req.method} ${req.url} -> ${res.statusCode}`);
        }
    });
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
    const segments = Http.pathSegments(Http.requestPath(req));
    if (segments.length < 2 || segments[0] !== 'api' || segments[1] !== 'v1') throw notFound('not found');
    const rest = segments.slice(2);
    const method = req.method;

    if (method === 'GET' && matches(rest, ['health'])) return health(res);
    if (method === 'GET' && matches(rest, ['manifest'])) return manifest(context, req, res);
    if (method === 'POST' && matches(rest, ['devices'])) return register(context, req, res);
    if (method === 'GET' && matches(rest, ['devices', null, 'bootstrap'])) {
        return bootstrap(context, req, res, rest[1]);
    }
    if (method === 'GET' && matches(rest, ['devices', null, 'config'])) {
        return deviceConfig(context, req, res, rest[1]);
    }
    if (method === 'GET' && matches(rest, ['catalog'])) return catalog(context, req, res);
    if (method === 'GET' && matches(rest, ['catalog', null, 'apk'])) return apk(context, req, res, rest[1]);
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
    const self = context.store.latest(SELF_PACKAGE);
    if (self === undefined) {
        throw notFound(
            `package ${SELF_PACKAGE} is not in the catalog; expected ${path.join(
                context.store.appsDir, SELF_PACKAGE,
            )}/*.apk`,
        );
    }
    Http.sendJson(res, 200, { config, selfApp: toMdmApp(self) });
}

function catalog(context, req, res) {
    requireDeviceToken(context, req);
    Http.sendJson(res, 200, context.store.catalog());
}

function manifest(context, req, res) {
    const base = context.config.publicUrl.replace(/\/+$/, '');
    const apps = context.store.catalog().apps.map((app) => ({
        ...app,
        iconUrl: null,
        apkUrl: `${base}/api/v1/catalog/${encodeURIComponent(app.packageName)}/apk`,
        source: 'catalog',
    }));
    Http.sendJson(res, 200, { name: 'tekit catalog', apps });
}

function apk(context, req, res, packageName) {
    Http.requireSafeSegment(packageName, 'package name');
    const app = context.store.latest(packageName);
    if (app === undefined) throw notFound(`package ${packageName} is not in the catalog`);
    if (!fs.existsSync(app.file)) throw notFound(`APK file for package ${packageName} is missing`);
    Http.sendFile(res, app.file);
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

/** The DeviceConfig every device gets: only the public URL and token vary. */
function effectiveConfig(config, device) {
    return {
        serverUrl: config.publicUrl,
        token: device.token,
        selfPackage: SELF_PACKAGE,
        download: DOWNLOAD,
        mitm: MITM,
        vpnPackages: VPN_PACKAGES,
    };
}

function toMdmApp(app) {
    return {
        appId: app.appId,
        name: app.name,
        packageName: SELF_PACKAGE,
        downloadUrl: selfAppDownloadUrl(app.md5),
        versionCode: app.versionCode,
        versionName: app.versionName,
        size: app.size,
        rating: app.rating,
        signature: app.signature,
        md5: app.md5,
    };
}

module.exports = { createServer };
