'use strict';

// Private Boot Network API. The device App pins the rewriter certificate and
// uses this listener for two things:
//
// - GET /status proves that it reaches the boot host;
// - POST /passthrough forwards one signed OEM API request to the origin, so the
//   public listener's V7 403 route is not consulted.
//
// The handler is separate from the mock/upstream handler: a request here never
// matches a mock route and is never forwarded except by the explicit passthrough
// frame. The path prefix and the status body are a frozen contract mirrored in
// the protocol module.

const PRIVATE_PATH_PREFIX = '/edeb7378-8a9a-4d61-9ab3-569b84d9d37b';
const PRIVATE_STATUS_PATH = `${PRIVATE_PATH_PREFIX}/status`;
const PRIVATE_PASSTHROUGH_PATH = `${PRIVATE_PATH_PREFIX}/passthrough`;
const PRIVATE_STATUS_BODY = '{"network":"tekit","role":"boot","version":1}';
const PRIVATE_STATUS_CONTENT_TYPE = 'application/json;charset=utf-8';
const PRIVATE_STATUS_METHOD = 'GET';
const PRIVATE_PASSTHROUGH_METHOD = 'POST';
const PASSTHROUGH_HOST = 'api.changyan.com';
const PASSTHROUGH_MAX_REQUEST_BYTES = 8 * 1024 * 1024;
const PASSTHROUGH_MAX_RESPONSE_BYTES = 16 * 1024 * 1024;

const TEXT_CONTENT_TYPE = 'text/plain; charset=utf-8';

function sendText(res, status, text, headers = {}) {
  res.writeHead(status, { 'content-type': TEXT_CONTENT_TYPE, ...headers });
  res.end(text);
}

function readBody(req, limit) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    req.on('data', chunk => {
      total += chunk.length;
      if (total > limit) {
        reject(new Error(`passthrough frame exceeds ${limit} bytes`));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => resolve(Buffer.concat(chunks)));
    req.on('error', reject);
  });
}

function headerObject(pairs) {
  if (!Array.isArray(pairs)) {
    throw new Error('headers must be an array of [name, value] pairs');
  }
  const headers = {};
  for (const pair of pairs) {
    if (!Array.isArray(pair) || pair.length !== 2 ||
        typeof pair[0] !== 'string' || typeof pair[1] !== 'string') {
      throw new Error('each header must be a [name, value] pair');
    }
    headers[pair[0]] = pair[1];
  }
  return headers;
}

function validateFrame(frame) {
  if (frame === null || typeof frame !== 'object' || Array.isArray(frame)) {
    throw new Error('the passthrough frame must be a JSON object');
  }
  if (typeof frame.method !== 'string' || !['GET', 'POST'].includes(frame.method)) {
    throw new Error('method must be GET or POST');
  }
  if (typeof frame.url !== 'string') {
    throw new Error('url must be a string');
  }
  let target;
  try {
    target = new URL(frame.url);
  } catch {
    throw new Error('url is not a valid URL');
  }
  if (target.protocol !== 'https:' || target.hostname.toLowerCase() !== PASSTHROUGH_HOST) {
    throw new Error(`only https://${PASSTHROUGH_HOST} may be relayed`);
  }
  const headers = headerObject(frame.headers);
  let body = null;
  if (frame.bodyBase64 !== null && frame.bodyBase64 !== undefined) {
    if (typeof frame.bodyBase64 !== 'string') {
      throw new Error('bodyBase64 must be a string or null');
    }
    body = Buffer.from(frame.bodyBase64, 'base64');
    if (body.length > PASSTHROUGH_MAX_REQUEST_BYTES) {
      throw new Error('passthrough request body is too large');
    }
  }
  return { method: frame.method, url: target.toString(), headers, body };
}

function responseHeaders(headers) {
  const pairs = [];
  for (const [name, value] of Object.entries(headers)) {
    if (value === undefined || value === null) continue;
    if (Array.isArray(value)) {
      for (const item of value) pairs.push([name, String(item)]);
    } else {
      pairs.push([name, String(value)]);
    }
  }
  return pairs;
}

async function handlePassthrough(req, res, passthrough, log) {
  if (typeof passthrough?.forward !== 'function') {
    req.resume();
    sendText(res, 503, 'Passthrough Unavailable');
    return;
  }
  let frame;
  try {
    const raw = await readBody(req, PASSTHROUGH_MAX_REQUEST_BYTES);
    frame = validateFrame(JSON.parse(raw.toString('utf8')));
  } catch (error) {
    req.resume();
    log(`[private] passthrough rejected: ${error.message}`);
    sendText(res, 400, 'Bad Request');
    return;
  }
  try {
    const response = await passthrough.forward(frame);
    if (response.body.length > PASSTHROUGH_MAX_RESPONSE_BYTES) {
      throw new Error('origin response is too large');
    }
    const payload = JSON.stringify({
      status: response.status,
      headers: responseHeaders(response.headers),
      bodyBase64: response.body.toString('base64'),
    });
    log(`[private] POST ${PRIVATE_PASSTHROUGH_PATH} -> ${frame.method} ${frame.url} ${response.status}`);
    res.writeHead(200, { 'content-type': PRIVATE_STATUS_CONTENT_TYPE });
    res.end(payload);
  } catch (error) {
    log(`[private] passthrough failed: ${error.code ?? error.message}`);
    sendText(res, 502, 'Bad Gateway');
  }
}

function createPrivateHandler({ log = console.log, passthrough = null } = {}) {
  return function handlePrivateRequest(req, res) {
    let pathname;
    try {
      pathname = new URL(req.url, 'https://private.invalid').pathname;
    } catch {
      req.resume();
      sendText(res, 400, 'Bad Request');
      return;
    }

    if (pathname === PRIVATE_PASSTHROUGH_PATH) {
      if (req.method !== PRIVATE_PASSTHROUGH_METHOD) {
        req.resume();
        log(`[private] ${req.method} ${pathname} -> method-not-allowed`);
        sendText(res, 405, 'Method Not Allowed', { allow: PRIVATE_PASSTHROUGH_METHOD });
        return;
      }
      handlePassthrough(req, res, passthrough, log);
      return;
    }

    if (pathname !== PRIVATE_STATUS_PATH) {
      req.resume();
      log(`[private] ${req.method} ${pathname} -> not-found`);
      sendText(res, 404, 'Not Found');
      return;
    }

    if (req.method !== PRIVATE_STATUS_METHOD) {
      req.resume();
      log(`[private] ${req.method} ${pathname} -> method-not-allowed`);
      sendText(res, 405, 'Method Not Allowed', { allow: PRIVATE_STATUS_METHOD });
      return;
    }

    req.resume();
    log(`[private] GET ${pathname} -> status`);
    res.writeHead(200, { 'content-type': PRIVATE_STATUS_CONTENT_TYPE });
    res.end(PRIVATE_STATUS_BODY);
  };
}

module.exports = {
  PASSTHROUGH_HOST,
  PASSTHROUGH_MAX_REQUEST_BYTES,
  PASSTHROUGH_MAX_RESPONSE_BYTES,
  PRIVATE_PASSTHROUGH_METHOD,
  PRIVATE_PASSTHROUGH_PATH,
  PRIVATE_PATH_PREFIX,
  PRIVATE_STATUS_BODY,
  PRIVATE_STATUS_CONTENT_TYPE,
  PRIVATE_STATUS_METHOD,
  PRIVATE_STATUS_PATH,
  createPrivateHandler,
  validateFrame,
};
