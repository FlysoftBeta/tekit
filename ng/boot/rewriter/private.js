'use strict';

// Private Boot Network status API. The device App pins the rewriter
// certificate and reads the status document to prove that it reaches the boot
// host. The path prefix and the body are a frozen contract mirrored in the
// protocol module; the device decodes the fixed JSON and checks every field.
//
// The handler is separate from the mock/upstream handler: a request here never
// matches a mock route and is never forwarded.

const PRIVATE_PATH_PREFIX = '/edeb7378-8a9a-4d61-9ab3-569b84d9d37b';
const PRIVATE_STATUS_PATH = `${PRIVATE_PATH_PREFIX}/status`;
const PRIVATE_STATUS_BODY = '{"network":"tekit","role":"boot","version":1}';
const PRIVATE_STATUS_CONTENT_TYPE = 'application/json;charset=utf-8';
const PRIVATE_STATUS_METHOD = 'GET';

const TEXT_CONTENT_TYPE = 'text/plain; charset=utf-8';

function sendText(res, status, text, headers = {}) {
  res.writeHead(status, { 'content-type': TEXT_CONTENT_TYPE, ...headers });
  res.end(text);
}

function createPrivateHandler({ log = console.log } = {}) {
  return function handlePrivateRequest(req, res) {
    let pathname;
    try {
      pathname = new URL(req.url, 'https://private.invalid').pathname;
    } catch {
      req.resume();
      sendText(res, 400, 'Bad Request');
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
  PRIVATE_PATH_PREFIX,
  PRIVATE_STATUS_BODY,
  PRIVATE_STATUS_CONTENT_TYPE,
  PRIVATE_STATUS_METHOD,
  PRIVATE_STATUS_PATH,
  createPrivateHandler,
};
