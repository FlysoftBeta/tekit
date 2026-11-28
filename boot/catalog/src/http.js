'use strict';

// HTTP plumbing: path decoding and responses.
// Handlers throw AppError; this module only renders it.

const fs = require('node:fs');

const { badRequest } = require('./errors');
const { isSafeSegment } = require('./wire');

/** Any APK, as expected by the boot installer and the App. */
const APK_CONTENT_TYPE = 'application/vnd.android.package-archive';

function sendJson(res, status, value) {
    const body = Buffer.from(JSON.stringify(value), 'utf8');
    res.writeHead(status, {
        'Content-Type': 'application/json; charset=utf-8',
        'Content-Length': body.length,
    });
    res.end(body);
}

function sendError(res, status, code, message) {
    sendJson(res, status, { error: code, message });
}

function sendFile(res, filePath) {
    const stat = fs.statSync(filePath);
    res.writeHead(200, { 'Content-Type': APK_CONTENT_TYPE, 'Content-Length': stat.size });
    const stream = fs.createReadStream(filePath);
    stream.on('error', () => res.destroy());
    stream.pipe(res);
}

/** The still-encoded path of the request target, without the query. */
function requestPath(req) {
    const target = req.url === undefined ? '/' : req.url;
    const queryIndex = target.indexOf('?');
    return queryIndex < 0 ? target : target.slice(0, queryIndex);
}

function pathSegments(rawPath) {
    return rawPath
        .split('/')
        .filter((segment) => segment !== '')
        .map(decodeSegment);
}

function decodeSegment(segment) {
    try {
        return decodeURIComponent(segment);
    } catch {
        throw badRequest(`invalid path encoding: ${segment}`);
    }
}

/** Rejects names that could escape the data directory when used as a path segment. */
function requireSafeSegment(value, what) {
    if (!isSafeSegment(value)) throw badRequest(`invalid ${what}: ${value}`);
    return value;
}

module.exports = {
    sendJson,
    sendError,
    sendFile,
    requestPath,
    pathSegments,
    requireSafeSegment,
};
