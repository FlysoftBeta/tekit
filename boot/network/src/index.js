#!/usr/bin/env node
'use strict';

const { loadConfig } = require('./config');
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
    const runtime = await startServers(config);
    console.log(`[network] config ${config.configPath}`);
    console.log(`[network] routes ${config.routes.length}, apk ${config.apk ? config.apk.file : 'off'}`);
    if (runtime.httpServer) {
      console.log(`[network] http listening on :${runtime.httpServer.address().port}`);
    }
    if (runtime.httpsServer) {
      console.log(`[network] https listening on :${runtime.httpsServer.address().port}`);
    }
  } catch (err) {
    console.error(`[network] ${err.message}`);
    process.exitCode = 1;
  }
}

main();
