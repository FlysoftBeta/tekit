'use strict';

// HTTP API: the public app manifest and APK downloads. Handlers throw AppError;
// the server renders it as strict JSON.

const fs = require('node:fs');
const http = require('node:http');

const { AppError, notFound } = require('./errors');
const Http = require('./http');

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

module.exports = { createServer };
