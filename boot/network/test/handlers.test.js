'use strict';

const assert = require('node:assert/strict');
const http = require('node:http');
const { test } = require('node:test');
const { createHandlers, logViolationTypes } = require('../src/handlers');
const { httpRequest } = require('./helpers');

function startHandlerServer(handlers) {
  const server = http.createServer((req, res) => {
    handlers.logStrategy(req, res, new URL(req.url, 'http://log-strategy.test'));
  });
  return new Promise(resolve => {
    server.listen(0, '127.0.0.1', () => resolve({
      server,
      port: server.address().port,
      close: () => new Promise(done => server.close(done)),
    }));
  });
}

async function captureConsole(fn) {
  const logs = [];
  const errors = [];
  const { log, error } = console;
  console.log = (...args) => logs.push(args.join(' '));
  console.error = (...args) => errors.push(args.join(' '));
  try {
    await fn(logs, errors);
  } finally {
    console.log = log;
    console.error = error;
  }
  return { logs, errors };
}

test('logStrategy forwards the response untouched and logs dataList violation types', async () => {
  const body = JSON.stringify({
    dataList: [
      {
        violationTypeModelList: [
          { violationTypeCode: 'V001', violationTypeStatus: 1 },
          { violationTypeCode: 'V002', violationTypeStatus: 0 },
        ],
      },
      { violationTypeModelList: [{ violationTypeCode: 'V003', violationTypeStatus: 1 }] },
    ],
  });
  const seenRequestHeaders = [];
  const upstream = {
    passthrough(req, res) {
      seenRequestHeaders.push(req.headers['accept-encoding']);
      res.writeHead(200, { 'content-type': 'application/json' });
      res.write(body.slice(0, 7));
      res.end(body.slice(7));
      return Promise.resolve();
    },
  };
  const server = await startHandlerServer(createHandlers(upstream));
  try {
    const { logs, errors } = await captureConsole(async () => {
      const response = await httpRequest(server.port, {
        requestPath: '/mdm/getDevStrategyListV4',
        headers: { 'accept-encoding': 'gzip' },
      });
      assert.equal(response.status, 200);
      assert.equal(response.body.toString('utf8'), body);
    });
    assert.deepEqual(seenRequestHeaders, [undefined]);
    assert.deepEqual(errors, []);
    assert.deepEqual(logs, [
      '[dataList] /mdm/getDevStrategyListV4 [[["V001",1],["V002",0]],[["V003",1]]]',
    ]);
  } finally {
    await server.close();
  }
});

test('logStrategy logs a parse error without breaking the response', async () => {
  const upstream = {
    passthrough(req, res) {
      res.writeHead(200, { 'content-type': 'text/plain' });
      res.end('not json');
      return Promise.resolve();
    },
  };
  const server = await startHandlerServer(createHandlers(upstream));
  try {
    const { logs, errors } = await captureConsole(async () => {
      const response = await httpRequest(server.port, { requestPath: '/mdm/getUserStrategyListV4' });
      assert.equal(response.status, 200);
      assert.equal(response.body.toString('utf8'), 'not json');
    });
    assert.deepEqual(logs, []);
    assert.equal(errors.length, 1);
    assert.match(errors[0], /^\[dataList\] \/mdm\/getUserStrategyListV4: /);
  } finally {
    await server.close();
  }
});

test('logViolationTypes logs an empty list for a body without dataList', () => {
  const logs = [];
  const { log } = console;
  console.log = (...args) => logs.push(args.join(' '));
  try {
    logViolationTypes('/mdm/x', Buffer.from('{}'));
  } finally {
    console.log = log;
  }
  assert.deepEqual(logs, ['[dataList] /mdm/x []']);
});
