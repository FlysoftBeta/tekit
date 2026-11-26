'use strict';

// Minimal RFC 6455 server-side implementation: just enough for the private API's
// passthrough channel (unfragmented or fragmented text messages, ping/pong and
// close). Frames are parsed from a stream and the connection is driven by
// callbacks; the caller owns message handling.

const crypto = require('node:crypto');

const WS_GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11';
const OPCODE = {
  CONTINUATION: 0x0,
  TEXT: 0x1,
  BINARY: 0x2,
  CLOSE: 0x8,
  PING: 0x9,
  PONG: 0xa,
};
const CLOSE_NORMAL = 1000;
const CLOSE_PROTOCOL_ERROR = 1002;
const CLOSE_UNSUPPORTED_DATA = 1003;
const CLOSE_POLICY_VIOLATION = 1008;
const CLOSE_MESSAGE_TOO_BIG = 1009;
const MAX_MESSAGE_BYTES = 8 * 1024 * 1024;

function acceptKey(key) {
  return crypto.createHash('sha1').update(key + WS_GUID).digest('base64');
}

/** Encodes one frame; `mask` is only used by clients (the tests). */
function encodeFrame(opcode, payload, { fin = true, mask = false } = {}) {
  const data = Buffer.isBuffer(payload) ? payload : Buffer.from(payload ?? '', 'utf8');
  const length = data.length;
  let headerLength;
  if (length < 126) {
    headerLength = 2;
  } else if (length <= 0xffff) {
    headerLength = 4;
  } else {
    headerLength = 10;
  }
  const maskLength = mask ? 4 : 0;
  const frame = Buffer.allocUnsafe(headerLength + maskLength + length);
  frame[0] = (fin ? 0x80 : 0) | (opcode & 0x0f);
  const maskBit = mask ? 0x80 : 0;
  if (length < 126) {
    frame[1] = maskBit | length;
  } else if (length <= 0xffff) {
    frame[1] = maskBit | 126;
    frame.writeUInt16BE(length, 2);
  } else {
    frame[1] = maskBit | 127;
    frame.writeBigUInt64BE(BigInt(length), 2);
  }
  let offset = headerLength;
  if (mask) {
    const key = crypto.randomBytes(4);
    key.copy(frame, offset);
    offset += 4;
    for (let i = 0; i < length; i++) {
      frame[offset + i] = data[i] ^ key[i & 3];
    }
  } else {
    data.copy(frame, offset);
  }
  return frame;
}

function closePayload(code, reason) {
  const text = Buffer.from(reason ?? '', 'utf8').subarray(0, 123);
  const payload = Buffer.allocUnsafe(2 + text.length);
  payload.writeUInt16BE(code, 0);
  text.copy(payload, 2);
  return payload;
}

class FrameParser {
  /**
   * `masked` is 'require' for server connections (clients must mask), 'forbid'
   * for the test client and 'any' for generic use.
   */
  constructor({
    onText = () => {},
    onBinary = () => {},
    onPing = () => {},
    onPong = () => {},
    onClose = () => {},
    onError = () => {},
    masked = 'require',
    maxMessageBytes = MAX_MESSAGE_BYTES,
  } = {}) {
    this.onText = onText;
    this.onBinary = onBinary;
    this.onPing = onPing;
    this.onPong = onPong;
    this.onClose = onClose;
    this.onError = onError;
    this.masked = masked;
    this.maxMessageBytes = maxMessageBytes;
    this.buffer = Buffer.alloc(0);
    this.fragments = null;
    this.fragmentBytes = 0;
    this.stopped = false;
  }

  push(chunk) {
    if (this.stopped) {
      return;
    }
    this.buffer = this.buffer.length === 0 ? chunk : Buffer.concat([this.buffer, chunk]);
    this.drain();
  }

  fail(code, message) {
    if (this.stopped) {
      return;
    }
    this.stopped = true;
    this.onError(code, message);
  }

  drain() {
    while (!this.stopped && this.buffer.length >= 2) {
      const first = this.buffer[0];
      const second = this.buffer[1];
      const fin = (first & 0x80) !== 0;
      const rsv = first & 0x70;
      const opcode = first & 0x0f;
      const isMasked = (second & 0x80) !== 0;
      let length = second & 0x7f;
      let offset = 2;
      if (rsv !== 0) {
        this.fail(CLOSE_PROTOCOL_ERROR, 'reserved bits must be zero');
        return;
      }
      if (this.masked === 'require' && !isMasked) {
        this.fail(CLOSE_PROTOCOL_ERROR, 'client frames must be masked');
        return;
      }
      if (this.masked === 'forbid' && isMasked) {
        this.fail(CLOSE_PROTOCOL_ERROR, 'server frames must not be masked');
        return;
      }
      if (length === 126) {
        if (this.buffer.length < 4) {
          return;
        }
        length = this.buffer.readUInt16BE(2);
        offset = 4;
      } else if (length === 127) {
        if (this.buffer.length < 10) {
          return;
        }
        const big = this.buffer.readBigUInt64BE(2);
        if (big > BigInt(Number.MAX_SAFE_INTEGER)) {
          this.fail(CLOSE_MESSAGE_TOO_BIG, 'frame is too big');
          return;
        }
        length = Number(big);
        offset = 10;
      }
      const isControl = opcode >= 0x8;
      if (isControl && (!fin || length > 125)) {
        this.fail(CLOSE_PROTOCOL_ERROR, 'invalid control frame');
        return;
      }
      if (length > this.maxMessageBytes) {
        this.fail(CLOSE_MESSAGE_TOO_BIG, 'frame is too big');
        return;
      }
      const total = offset + (isMasked ? 4 : 0) + length;
      if (this.buffer.length < total) {
        return;
      }
      let payload = this.buffer.subarray(offset + (isMasked ? 4 : 0), total);
      if (isMasked) {
        const mask = this.buffer.subarray(offset, offset + 4);
        const unmasked = Buffer.allocUnsafe(length);
        for (let i = 0; i < length; i++) {
          unmasked[i] = payload[i] ^ mask[i & 3];
        }
        payload = unmasked;
      } else {
        payload = Buffer.from(payload);
      }
      this.buffer = this.buffer.subarray(total);
      this.handleFrame(fin, opcode, payload);
    }
  }

  handleFrame(fin, opcode, payload) {
    if (opcode === OPCODE.CLOSE) {
      this.stopped = true;
      this.onClose(payload);
      return;
    }
    if (opcode === OPCODE.PING) {
      this.onPing(payload);
      return;
    }
    if (opcode === OPCODE.PONG) {
      this.onPong(payload);
      return;
    }
    if (opcode === OPCODE.TEXT || opcode === OPCODE.BINARY) {
      if (this.fragments !== null) {
        this.fail(CLOSE_PROTOCOL_ERROR, 'new data frame during fragmented message');
        return;
      }
      if (fin) {
        this.deliver(opcode, [payload]);
        return;
      }
      this.fragments = opcode;
      this.fragmentBytes = payload.length;
      this.fragmentsChunks = [payload];
      return;
    }
    if (opcode === OPCODE.CONTINUATION) {
      if (this.fragments === null) {
        this.fail(CLOSE_PROTOCOL_ERROR, 'continuation without a message');
        return;
      }
      this.fragmentBytes += payload.length;
      if (this.fragmentBytes > this.maxMessageBytes) {
        this.fail(CLOSE_MESSAGE_TOO_BIG, 'message is too big');
        return;
      }
      this.fragmentsChunks.push(payload);
      if (fin) {
        const messageOpcode = this.fragments;
        const chunks = this.fragmentsChunks;
        this.fragments = null;
        this.fragmentsChunks = null;
        this.fragmentBytes = 0;
        this.deliver(messageOpcode, chunks);
      }
      return;
    }
    this.fail(CLOSE_PROTOCOL_ERROR, `unsupported opcode ${opcode}`);
  }

  deliver(opcode, chunks) {
    const message = Buffer.concat(chunks);
    if (opcode === OPCODE.TEXT) {
      this.onText(message.toString('utf8'));
    } else {
      this.onBinary(message);
    }
  }
}

/**
 * Wraps an upgraded socket in a server-side connection. `onText` receives every
 * complete text message; the callback may be async and its rejection is ignored
 * by the socket layer (the handler reports failures per message).
 */
function createServerConnection(socket, { onText = () => {}, onBinary = null, maxMessageBytes } = {}) {
  let closed = false;
  const connection = {
    socket,
    get closed() {
      return closed;
    },
    sendText(text) {
      if (!closed) {
        socket.write(encodeFrame(OPCODE.TEXT, text));
      }
    },
    sendClose(code = CLOSE_NORMAL, reason = '') {
      if (closed) {
        return;
      }
      closed = true;
      socket.write(encodeFrame(OPCODE.CLOSE, closePayload(code, reason)));
      socket.end();
    },
    destroy() {
      closed = true;
      socket.destroy();
    },
  };

  const parser = new FrameParser({
    masked: 'require',
    maxMessageBytes,
    onText: (text) => {
      if (closed) {
        return;
      }
      try {
        const result = onText(text);
        if (result && typeof result.catch === 'function') {
          result.catch((error) => {
            console.error('[websocket] text handler failed:', error?.message ?? error);
            connection.sendClose(1011, 'handler failed');
          });
        }
      } catch (error) {
        console.error('[websocket] text handler threw:', error?.message ?? error);
        connection.sendClose(1011, 'handler failed');
      }
    },
    onBinary: () => connection.sendClose(CLOSE_UNSUPPORTED_DATA, 'binary frames are not supported'),
    onPing: (payload) => {
      if (!closed) {
        socket.write(encodeFrame(OPCODE.PONG, payload));
      }
    },
    onPong: () => {},
    onClose: () => {
      if (closed) {
        return;
      }
      closed = true;
      socket.write(encodeFrame(OPCODE.CLOSE, closePayload(CLOSE_NORMAL, '')));
      socket.end();
    },
    onError: (code, message) => {
      if (closed) {
        return;
      }
      closed = true;
      socket.write(encodeFrame(OPCODE.CLOSE, closePayload(code, message)));
      socket.destroy();
    },
  });

  socket.on('data', (chunk) => parser.push(chunk));
  socket.on('error', () => socket.destroy());
  socket.on('close', () => {
    closed = true;
  });
  return { connection, feed: (chunk) => parser.push(chunk) };
}

function writeUpgradeRejection(socket, status, message) {
  const body = Buffer.from(`${message}\n`, 'utf8');
  socket.write(
    `HTTP/1.1 ${status}\r\n` +
    'Connection: close\r\n' +
    'Content-Type: text/plain; charset=utf-8\r\n' +
    `Content-Length: ${body.length}\r\n` +
    '\r\n',
  );
  socket.end(body);
}

function isWebSocketRequest(req) {
  const upgrade = (req.headers.upgrade ?? '').toLowerCase();
  const connection = (req.headers.connection ?? '').toLowerCase();
  return upgrade === 'websocket' && connection.split(',').some(part => part.trim() === 'upgrade');
}

/**
 * Completes a WebSocket upgrade on [socket]. Returns the connection when the
 * handshake is accepted, or null after rejecting the socket.
 */
function acceptUpgrade(req, socket, head, options) {
  if (!isWebSocketRequest(req)) {
    writeUpgradeRejection(socket, '400 Bad Request', 'WebSocket upgrade required');
    return null;
  }
  if (req.method !== 'GET') {
    writeUpgradeRejection(socket, '405 Method Not Allowed', 'GET required');
    return null;
  }
  const key = req.headers['sec-websocket-key'];
  const version = req.headers['sec-websocket-version'];
  if (typeof key !== 'string' || typeof version !== 'string' || version !== '13') {
    writeUpgradeRejection(socket, '400 Bad Request', 'invalid WebSocket handshake');
    return null;
  }
  if (Buffer.from(key, 'base64').length !== 16) {
    writeUpgradeRejection(socket, '400 Bad Request', 'invalid Sec-WebSocket-Key');
    return null;
  }
  socket.write(
    'HTTP/1.1 101 Switching Protocols\r\n' +
    'Upgrade: websocket\r\n' +
    'Connection: Upgrade\r\n' +
    `Sec-WebSocket-Accept: ${acceptKey(key)}\r\n` +
    '\r\n',
  );
  const { connection, feed } = createServerConnection(socket, options);
  socket.setNoDelay(true);
  if (head && head.length > 0) {
    feed(head);
  }
  return connection;
}

module.exports = {
  CLOSE_POLICY_VIOLATION,
  MAX_MESSAGE_BYTES,
  OPCODE,
  FrameParser,
  acceptKey,
  acceptUpgrade,
  closePayload,
  encodeFrame,
  isWebSocketRequest,
};
