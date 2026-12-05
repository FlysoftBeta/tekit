'use strict';

// Private API of the boot network, served on `listen.privatePort` over TLS with
// the same certificate as the MITM listener:
//
//   GET /edeb7378-8a9a-4d61-9ab3-569b84d9d37b/status
//   WS  /edeb7378-8a9a-4d61-9ab3-569b84d9d37b/passthrough
//
// The status check is how teksystemd proves that the device traffic reaches the
// boot network. The WebSocket carries requests the device could not send itself:
// the host performs them and returns the raw response.

const { acceptUpgrade, isWebSocketRequest } = require('./websocket');
const { JSON_CONTENT_TYPE } = require('./routes');

const PRIVATE_API_PREFIX = '/edeb7378-8a9a-4d61-9ab3-569b84d9d37b';
const STATUS_PATH = `${PRIVATE_API_PREFIX}/status`;
const PASSTHROUGH_PATH = `${PRIVATE_API_PREFIX}/passthrough`;
const STATUS_BODY = JSON.stringify({ network: 'tekit', role: 'boot', version: 1 });

function sendText(res, status, text) {
  res.writeHead(status, { 'content-type': 'text/plain; charset=utf-8' });
  res.end(text);
}

function sendJson(res, status, body) {
  res.writeHead(status, { 'content-type': JSON_CONTENT_TYPE });
  res.end(body);
}

function requestPath(req) {
  try {
    return new URL(req.url, `https://${req.headers.host ?? 'bootnetwork'}`).pathname;
  } catch {
    return null;
  }
}

function createPrivateHandler({ log = console.log } = {}) {
  return function handlePrivateRequest(req, res) {
    const pathname = requestPath(req);
    if (pathname === null) {
      sendText(res, 400, 'Bad Request');
      return;
    }
    log(`[private] ${req.method} ${pathname}`);
    if (pathname === STATUS_PATH) {
      if (req.method !== 'GET') {
        sendText(res, 405, 'Method Not Allowed');
        return;
      }
      sendJson(res, 200, STATUS_BODY);
      return;
    }
    if (pathname === PASSTHROUGH_PATH) {
      sendText(res, 426, 'Upgrade Required');
      return;
    }
    sendText(res, 404, 'Not Found');
  };
}

function responseMessage(id, response) {
  return JSON.stringify({
    id,
    status: response.status,
    headers: response.headers,
    bodyBase64: response.body.toString('base64'),
  });
}

function failureMessage(id, error) {
  return JSON.stringify({
    id,
    status: 502,
    headers: [['content-type', 'text/plain; charset=utf-8']],
    bodyBase64: Buffer.from(`Bad Gateway: ${error.message}`, 'utf8').toString('base64'),
  });
}

function closeWithPolicyViolation(connection, message) {
  connection.sendClose(1008, message);
}

/**
 * Handles one text frame: `{"id":N,"method","url","headers":[[k,v]],"bodyBase64"}`
 * forwarded to the origin, answered with the same id. Frames are handled
 * concurrently, so a slow request does not block the next one.
 */
async function handlePassthroughMessage(connection, text, { relay, log = console.log } = {}) {
  let message;
  try {
    message = JSON.parse(text);
  } catch (error) {
    log(`[private] passthrough frame is not JSON: ${error.message}`);
    closeWithPolicyViolation(connection, 'invalid JSON');
    return;
  }
  if (message === null || typeof message !== 'object' || !Number.isInteger(message.id)) {
    closeWithPolicyViolation(connection, 'id is required');
    return;
  }
  const { id } = message;
  if (typeof message.method !== 'string' || typeof message.url !== 'string' || !Array.isArray(message.headers)) {
    closeWithPolicyViolation(connection, 'method, url and headers are required');
    return;
  }
  let body = null;
  if (message.bodyBase64 !== undefined && message.bodyBase64 !== null) {
    if (typeof message.bodyBase64 !== 'string') {
      closeWithPolicyViolation(connection, 'bodyBase64 must be a string');
      return;
    }
    body = Buffer.from(message.bodyBase64, 'base64');
  }
  try {
    const response = await relay({
      method: message.method,
      url: message.url,
      headers: message.headers,
      body,
    });
    connection.sendText(responseMessage(id, response));
  } catch (error) {
    log(`[private] passthrough ${message.method} ${message.url} failed: ${error.message}`);
    connection.sendText(failureMessage(id, error));
  }
}

function createPassthroughUpgradeHandler({ relay, log = console.log } = {}) {
  return function handleUpgrade(req, socket, head) {
    const pathname = requestPath(req);
    if (pathname !== PASSTHROUGH_PATH) {
      socket.write('HTTP/1.1 404 Not Found\r\nConnection: close\r\nContent-Length: 0\r\n\r\n');
      socket.destroy();
      return;
    }
    if (!isWebSocketRequest(req)) {
      socket.write('HTTP/1.1 400 Bad Request\r\nConnection: close\r\nContent-Length: 0\r\n\r\n');
      socket.destroy();
      return;
    }
    const pending = [];
    let connection = null;
    const deliver = (text) => {
      if (connection === null) {
        pending.push(text);
        return;
      }
      handlePassthroughMessage(connection, text, { relay, log }).catch((error) => {
        log(`[private] passthrough frame failed: ${error.message}`);
      });
    };
    connection = acceptUpgrade(req, socket, head, { onText: deliver });
    if (connection === null) {
      return;
    }
    log(`[private] websocket passthrough open from ${socket.remoteAddress ?? 'unknown'}`);
    for (const text of pending.splice(0)) {
      deliver(text);
    }
    socket.on('close', () => log('[private] websocket passthrough closed'));
  };
}

module.exports = {
  PASSTHROUGH_PATH,
  PRIVATE_API_PREFIX,
  STATUS_BODY,
  STATUS_PATH,
  createPassthroughUpgradeHandler,
  createPrivateHandler,
  handlePassthroughMessage,
};
