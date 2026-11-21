'use strict';

function logViolationTypes(pathname, body) {
  try {
    const parsed = JSON.parse(body.toString('utf8'));
    const list = (parsed.dataList ?? []).map(item =>
      (item.violationTypeModelList ?? []).map(model => [model.violationTypeCode, model.violationTypeStatus]));
    console.log(`[dataList] ${pathname} ${JSON.stringify(list)}`);
  } catch (err) {
    console.error(`[dataList] ${pathname}: ${err.message}`);
  }
}

function createHandlers({ passthrough }) {
  // logStrategy forwards the request upstream unchanged while buffering the
  // response, then prints the violation types carried by dataList. Buffered
  // chunks are written to the client as they arrive, so the response is never
  // delayed or altered by a failed parse.
  function logStrategy(req, res, url) {
    delete req.headers['accept-encoding'];
    const chunks = [];
    const { write, end } = res;

    res.write = function (chunk, ...args) {
      if (chunk) {
        chunks.push(Buffer.from(chunk));
      }
      return write.call(this, chunk, ...args);
    };

    res.end = function (chunk, ...args) {
      if (chunk && typeof chunk !== 'function') {
        chunks.push(Buffer.from(chunk));
      }
      logViolationTypes(url.pathname, Buffer.concat(chunks));
      return end.call(this, chunk, ...args);
    };

    return passthrough(req, res, url);
  }

  return { logStrategy };
}

module.exports = { createHandlers, logViolationTypes };
