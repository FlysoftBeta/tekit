'use strict';

// HTTP plumbing: strict JSON bodies, bearer auth, path decoding and responses.
// Handlers throw AppError; this module only renders it.

const fs = require('node:fs');

const { badRequest, unauthorized } = require('./errors');
const { ValidationError, isSafeSegment } = require('./wire');

const MAX_JSON_BODY = 1 << 20;
const BEARER_PREFIX = 'Bearer ';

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

/** Reads the request body up to [MAX_JSON_BODY] bytes, then parses it strictly. */
async function readJson(req, parse) {
    const declared = req.headers['content-length'];
    if (declared !== undefined) {
        const length = Number(declared);
        if (!Number.isSafeInteger(length) || length < 0) {
            throw badRequest(`invalid Content-Length: ${declared}`);
        }
        if (length > MAX_JSON_BODY) {
            req.resume();
            throw badRequest(`request body exceeds ${MAX_JSON_BODY} bytes`);
        }
    }
    const body = await readBody(req);
    if (body.length === 0) throw badRequest('request body is empty');
    let value;
    try {
        value = JSON.parse(body.toString('utf8'));
    } catch (error) {
        throw badRequest(`invalid JSON: ${error.message}`);
    }
    try {
        return parse(value);
    } catch (error) {
        if (error instanceof ValidationError) throw badRequest(error.message);
        throw error;
    }
}

function readBody(req) {
    return new Promise((resolve, reject) => {
        const chunks = [];
        let size = 0;
        let tooLarge = false;
        req.on('data', (chunk) => {
            size += chunk.length;
            if (size > MAX_JSON_BODY) {
                tooLarge = true;
                chunks.length = 0;
                return;
            }
            chunks.push(chunk);
        });
        req.on('end', () => {
            if (tooLarge) {
                reject(badRequest(`request body exceeds ${MAX_JSON_BODY} bytes`));
                return;
            }
            resolve(Buffer.concat(chunks));
        });
        req.on('error', reject);
    });
}

function bearerToken(req) {
    const header = req.headers.authorization;
    if (header === undefined) throw unauthorized('missing Authorization header');
    if (typeof header !== 'string' || !header.startsWith(BEARER_PREFIX)) {
        throw unauthorized('expected an Authorization header with a Bearer token');
    }
    const token = header.slice(BEARER_PREFIX.length).trim();
    if (token === '') throw unauthorized('empty Bearer token');
    return token;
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
    readJson,
    bearerToken,
    requestPath,
    pathSegments,
    requireSafeSegment,
};
