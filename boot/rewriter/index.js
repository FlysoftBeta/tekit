#!/usr/bin/env node
'use strict';

// Host-side boot rewriter entry point. Configuration comes from --config or
// boot/config/rewriter.json; there are no other command-line switches.

const { loadConfig, resolveConfigPath } = require('./config');
const { loadCertPem } = require('./cert');
const { startServers } = require('./server');

const USAGE = 'usage: node rewriter/index.js [--config <path>]';

function parseArgs(argv) {
  let configPath = null;
  let help = false;

  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === '--help' || arg === '-h') {
      help = true;
    } else if (arg === '--config') {
      if (configPath !== null) {
        throw new Error('--config specified more than once');
      }
      const value = argv[i + 1];
      if (value === undefined || value === '') {
        throw new Error('--config requires a path');
      }
      configPath = value;
      i += 1;
    } else if (arg.startsWith('--config=')) {
      if (configPath !== null) {
        throw new Error('--config specified more than once');
      }
      const value = arg.slice('--config='.length);
      if (value === '') {
        throw new Error('--config requires a path');
      }
      configPath = value;
    } else {
      throw new Error(`unknown argument "${arg}"`);
    }
  }

  return { configPath, help };
}

function formatAddress(server) {
  const address = server.address();
  if (address === null) {
    return 'unknown';
  }
  const host = address.family === 'IPv6' ? `[${address.address}]` : address.address;
  return `${host}:${address.port}`;
}

async function main(argv = process.argv.slice(2)) {
  let options;
  try {
    options = parseArgs(argv);
  } catch (err) {
    console.error(`[rewriter] ${err.message}`);
    console.error(USAGE);
    process.exitCode = 2;
    return;
  }

  if (options.help) {
    console.log(USAGE);
    return;
  }

  let config;
  try {
    config = loadConfig(options.configPath ?? resolveConfigPath());
  } catch (err) {
    console.error(`[rewriter] ${err.message}`);
    process.exitCode = 1;
    return;
  }

  let certPem = null;
  if (config.httpsPort !== null || config.privatePort !== null) {
    try {
      certPem = loadCertPem(config.cert);
    } catch (err) {
      console.error(`[rewriter] ${err.message}`);
      process.exitCode = 1;
      return;
    }
  }

  console.log(`[rewriter] config ${config.configPath}`);
  const enabledMocks = Object.values(config.mocks).filter(Boolean).length;
  console.log(`[rewriter] mocks ${enabledMocks}/${Object.keys(config.mocks).length} enabled`);
  console.log(`[rewriter] upstream ${config.upstream ? 'enabled' : 'disabled'}`);

  let runtime;
  try {
    runtime = await startServers(config, { certPem });
  } catch (err) {
    console.error(`[rewriter] ${err.message}`);
    process.exitCode = 1;
    return;
  }

  if (runtime.httpServer !== null) {
    console.log(`[rewriter] http listening on http://${formatAddress(runtime.httpServer)}`);
  }
  if (runtime.httpsServer !== null) {
    console.log(`[rewriter] https listening on https://${formatAddress(runtime.httpsServer)}`);
  }
  if (runtime.privateServer !== null) {
    console.log(`[rewriter] private listening on https://${formatAddress(runtime.privateServer)}`);
  }

  let shuttingDown = false;
  const shutdown = signal => {
    if (shuttingDown) {
      console.error(`[rewriter] ${signal}: forcing exit`);
      process.exit(1);
    }
    shuttingDown = true;
    console.log(`[rewriter] ${signal}: closing listeners`);
    runtime.close().then(() => {
      console.log('[rewriter] stopped');
    }).catch(err => {
      console.error(`[rewriter] close failed: ${err.message}`);
      process.exitCode = 1;
    });
  };

  process.on('SIGINT', () => shutdown('SIGINT'));
  process.on('SIGTERM', () => shutdown('SIGTERM'));
}

if (require.main === module) {
  main().catch(err => {
    console.error(`[rewriter] ${err.message}`);
    process.exitCode = 1;
  });
}

module.exports = { main, parseArgs };
