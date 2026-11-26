'use strict';

// Minimal RFC 6455 client used by the tests: masked client frames, unmasked
// server frames, text/control queues.

const crypto = require('node:crypto');
const tls = require('node:tls');
const { FrameParser, OPCODE, encodeFrame } = require('../src/websocket');

const DEFAULT_TIMEOUT_MS = 5_000;

function take(queue, waiters, value) {
  if (waiters.length > 0) {
    waiters.shift()(value);
    return;
  }
  queue.push(value);
}

function nextFrom(queue, waiters, resolve) {
  if (queue.length > 0) {
    resolve(queue.shift());
    return;
  }
  waiters.push(resolve);
}

function connectWebSocket({ port, path, servername = 'api.changyan.com', headers = {} }) {
  return new Promise((resolve, reject) => {
    const socket = tls.connect({
      host: '127.0.0.1',
      port,
      servername,
      rejectUnauthorized: false,
    });
    const key = crypto.randomBytes(16).toString('base64');
    let handshake = Buffer.alloc(0);
    let settled = false;
    const failOnce = (error) => {
      if (settled) {
        return;
      }
      settled = true;
      reject(error);
    };
    socket.once('error', failOnce);
    socket.once('secureConnect', () => {
      const extra = Object.entries(headers)
        .map(([name, value]) => `${name}: ${value}\r\n`)
        .join('');
      socket.write(
        `GET ${path} HTTP/1.1\r\n` +
        `Host: ${servername}:${port}\r\n` +
        'Upgrade: websocket\r\n' +
        'Connection: Upgrade\r\n' +
        `Sec-WebSocket-Key: ${key}\r\n` +
        'Sec-WebSocket-Version: 13\r\n' +
        extra +
        '\r\n',
      );
    });

    const texts = [];
    const textWaiters = [];
    const controls = [];
    const controlWaiters = [];
    let parser = null;

    const pushControl = (opcode, payload) => {
      const index = controlWaiters.findIndex(waiter => waiter.opcode === opcode);
      if (index >= 0) {
        const [waiter] = controlWaiters.splice(index, 1);
        clearTimeout(waiter.timer);
        waiter.resolve({ opcode, payload });
        return;
      }
      controls.push({ opcode, payload });
    };

    const onData = (chunk) => {
      handshake = Buffer.concat([handshake, chunk]);
      const end = handshake.indexOf('\r\n\r\n');
      if (end < 0) {
        return;
      }
      socket.off('data', onData);
      const head = handshake.subarray(0, end).toString('latin1');
      if (!/^HTTP\/1\.1 101 /.test(head)) {
        failOnce(new Error(`websocket handshake failed: ${head.split('\r\n')[0]}`));
        return;
      }
      if (/sec-websocket-accept:\s*\S+/i.exec(head) === null) {
        failOnce(new Error('websocket handshake has no Sec-WebSocket-Accept'));
        return;
      }
      parser = new FrameParser({
        masked: 'forbid',
        onText: (text) => take(texts, textWaiters, text),
        onPing: (payload) => pushControl(OPCODE.PING, payload),
        onPong: (payload) => pushControl(OPCODE.PONG, payload),
        onClose: (payload) => pushControl(OPCODE.CLOSE, payload),
        onError: () => socket.destroy(),
      });
      socket.on('data', (data) => parser.push(data));
      socket.on('close', () => pushControl(OPCODE.CLOSE, Buffer.alloc(0)));
      const rest = handshake.subarray(end + 4);
      settled = true;
      resolve({
        socket,
        key,
        send(message) {
          socket.write(encodeFrame(OPCODE.TEXT, JSON.stringify(message), { mask: true }));
        },
        sendFrame(opcode, payload) {
          socket.write(encodeFrame(opcode, payload, { mask: true }));
        },
        nextText(timeoutMs = DEFAULT_TIMEOUT_MS) {
          return new Promise((resolveText, rejectText) => {
            const timer = setTimeout(() => rejectText(new Error('timed out waiting for a text frame')), timeoutMs);
            timer.unref();
            nextFrom(texts, textWaiters, (text) => {
              clearTimeout(timer);
              resolveText(text);
            });
          });
        },
        nextControl(opcode, timeoutMs = DEFAULT_TIMEOUT_MS) {
          const index = controls.findIndex(item => item.opcode === opcode);
          if (index >= 0) {
            return Promise.resolve(controls.splice(index, 1)[0]);
          }
          return new Promise((resolveControl, rejectControl) => {
            const timer = setTimeout(() => {
              const waiterIndex = controlWaiters.findIndex(waiter => waiter.timer === timer);
              if (waiterIndex >= 0) {
                controlWaiters.splice(waiterIndex, 1);
              }
              rejectControl(new Error(`timed out waiting for control frame ${opcode}`));
            }, timeoutMs);
            timer.unref();
            controlWaiters.push({ opcode, resolve: resolveControl, timer });
          });
        },
        waitClosed(timeoutMs = DEFAULT_TIMEOUT_MS) {
          return new Promise((resolveClosed, rejectClosed) => {
            const timer = setTimeout(() => rejectClosed(new Error('timed out waiting for close')), timeoutMs);
            timer.unref();
            socket.once('close', () => {
              clearTimeout(timer);
              resolveClosed();
            });
          });
        },
        close() {
          socket.destroy();
        },
      });
      if (rest.length > 0) {
        parser.push(rest);
      }
    };
    socket.on('data', onData);
  });
}

module.exports = { connectWebSocket };
