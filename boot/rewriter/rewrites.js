'use strict';

// Response rewrites for matched routes. A rewrite receives the buffered origin answer and returns
// the replacement document, or null to keep the origin answer as it is. The same limits as the
// device rewriter apply: POST, HTTP 200, identity/gzip, UTF-8 JSON, at most 4 MiB raw or decoded.

const zlib = require('node:zlib');

const MAX_REWRITE_BODY_BYTES = 4 * 1024 * 1024;
const JSON_CONTENT_TYPE = 'application/json;charset=utf-8';

function isPlainObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function headerValue(headers, name) {
  for (const [key, value] of Object.entries(headers)) {
    if (key.toLowerCase() === name) {
      return value;
    }
  }
  return undefined;
}

function encodingsOf(headers) {
  const value = headerValue(headers, 'content-encoding');
  const values = Array.isArray(value) ? value : [value ?? ''];
  return values
    .flatMap(item => String(item).split(','))
    .map(item => item.trim().toLowerCase())
    .filter(item => item !== '');
}

function decodeBody(headers, body) {
  if (body.length === 0 || body.length > MAX_REWRITE_BODY_BYTES) {
    return null;
  }
  const encodings = encodingsOf(headers);
  if (encodings.length === 0 || (encodings.length === 1 && encodings[0] === 'identity')) {
    return body;
  }
  if (encodings.length === 1 && encodings[0] === 'gzip') {
    try {
      return zlib.gunzipSync(body, { maxOutputLength: MAX_REWRITE_BODY_BYTES });
    } catch {
      return null;
    }
  }
  return null;
}

function rewrittenHeaders(headers) {
  const result = {};
  for (const [name, value] of Object.entries(headers)) {
    const lower = name.toLowerCase();
    if (lower === 'content-encoding' || lower === 'content-length') {
      continue;
    }
    result[lower] = value;
  }
  if (!Object.prototype.hasOwnProperty.call(result, 'content-type')) {
    result['content-type'] = JSON_CONTENT_TYPE;
  }
  return result;
}

/** Forces the OEM login-way answer to use message login through `data.isMessageLogin = 1`. */
function rewriteLoginWay(response) {
  if (response.status !== 200) {
    return null;
  }
  const decoded = decodeBody(response.headers, response.body);
  if (decoded === null) {
    return null;
  }
  let root;
  try {
    root = JSON.parse(decoded.toString('utf8'));
  } catch {
    return null;
  }
  if (!isPlainObject(root)) {
    return null;
  }
  const data = root.data;
  if (data === undefined || data === null) {
    root.data = { isMessageLogin: 1 };
  } else if (isPlainObject(data)) {
    data.isMessageLogin = 1;
  } else {
    return null;
  }
  return {
    status: response.status,
    headers: rewrittenHeaders(response.headers),
    body: Buffer.from(JSON.stringify(root), 'utf8'),
  };
}

const REWRITES = Object.freeze({ loginWay: rewriteLoginWay });

module.exports = {
  JSON_CONTENT_TYPE,
  MAX_REWRITE_BODY_BYTES,
  REWRITES,
  rewriteLoginWay,
};
