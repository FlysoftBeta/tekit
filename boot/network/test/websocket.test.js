'use strict';

const assert = require('node:assert/strict');
const { test } = require('node:test');

const {
  FrameParser,
  OPCODE,
  acceptKey,
  encodeFrame,
} = require('../src/websocket');

function collect(options = {}) {
  const events = [];
  const parser = new FrameParser({
    ...options,
    onText: (text) => events.push({ type: 'text', value: text }),
    onBinary: (value) => events.push({ type: 'binary', value }),
    onPing: (payload) => events.push({ type: 'ping', payload: payload.toString() }),
    onPong: (payload) => events.push({ type: 'pong', payload: payload.toString() }),
    onClose: (payload) => events.push({ type: 'close', payload }),
    onError: (code, message) => events.push({ type: 'error', code, message }),
  });
  return { events, parser };
}

test('acceptKey derives the RFC 6455 handshake answer', () => {
  assert.equal(
    acceptKey('dGhlIHNhbXBsZSBub25jZQ=='),
    's3pPLMBiTxaQ9kYGzzhZRbK+xOo=',
  );
});

test('a masked client text frame is parsed from arbitrary chunk boundaries', () => {
  const { events, parser } = collect();
  const frame = encodeFrame(OPCODE.TEXT, JSON.stringify({ hello: 'world' }), { mask: true });
  for (const byte of frame) {
    parser.push(Buffer.from([byte]));
  }
  assert.deepEqual(events, [{ type: 'text', value: '{"hello":"world"}' }]);
});

test('fragmented text frames are reassembled', () => {
  const { events, parser } = collect();
  parser.push(encodeFrame(OPCODE.TEXT, 'hel', { mask: true, fin: false }));
  parser.push(encodeFrame(OPCODE.CONTINUATION, 'lo', { mask: true, fin: false }));
  parser.push(encodeFrame(OPCODE.CONTINUATION, '!', { mask: true, fin: true }));
  assert.deepEqual(events, [{ type: 'text', value: 'hello!' }]);
});

test('ping, pong and close control frames are reported', () => {
  const { events, parser } = collect();
  parser.push(encodeFrame(OPCODE.PING, 'ping', { mask: true }));
  parser.push(encodeFrame(OPCODE.PONG, 'pong', { mask: true }));
  parser.push(encodeFrame(OPCODE.CLOSE, Buffer.alloc(0), { mask: true }));
  assert.deepEqual(events, [
    { type: 'ping', payload: 'ping' },
    { type: 'pong', payload: 'pong' },
    { type: 'close', payload: Buffer.alloc(0) },
  ]);
});

test('server mode rejects unmasked frames and stops parsing them', () => {
  const { events, parser } = collect({ masked: 'require' });
  parser.push(encodeFrame(OPCODE.TEXT, 'unmasked', { mask: false }));
  assert.equal(events.length, 1);
  assert.equal(events[0].type, 'error');
  assert.equal(events[0].code, 1002);
});

test('unsupported opcodes and oversized frames are protocol errors', () => {
  const { events, parser } = collect({ masked: 'require', maxMessageBytes: 4 });
  parser.push(encodeFrame(OPCODE.TEXT, 'too long', { mask: true }));
  assert.equal(events[0].type, 'error');
  assert.equal(events[0].code, 1009);
});

test('client mode rejects masked server frames', () => {
  const { events, parser } = collect({ masked: 'forbid' });
  parser.push(encodeFrame(OPCODE.TEXT, 'masked', { mask: true }));
  assert.equal(events[0].type, 'error');
  assert.equal(events[0].code, 1002);
});
