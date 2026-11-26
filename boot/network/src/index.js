#!/usr/bin/env node
'use strict';

const { loadConfig } = require('./config');
const { loadCertPem } = require('./cert');
const { startServers } = require('./server');

async function main() {
  let config;
  try {
    config = loadConfig();
  } catch (err) {
    console.error(`[network] ${err.message}`);
    process.exitCode = 1;
    return;
  }

  try {
    const needsTls = config.httpsPort !== null || config.privatePort !== null;
    const certPem = needsTls ? loadCertPem() : null;
    const runtime = await startServers(config, { certPem });
    console.log(`[network] config ${config.configPath}`);
    if (runtime.httpServer) {
      console.log(`[network] http listening on :${runtime.httpServer.address().port}`);
    }
    if (runtime.httpsServer) {
      console.log(`[network] https listening on :${runtime.httpsServer.address().port}`);
    }
    if (runtime.privateServer) {
      console.log(`[network] private API listening on :${runtime.privateServer.address().port}`);
    }
  } catch (err) {
    console.error(`[network] ${err.message}`);
    process.exitCode = 1;
  }
}

main();
