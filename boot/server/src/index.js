#!/usr/bin/env node
'use strict';

// Reads `<package>/config.json`, imports the configured APKs into the catalog,
// then serves HTTP. There are no command-line arguments.

const path = require('node:path');

const { loadConfig } = require('./config');
const { importApps } = require('./import');
const { createServer } = require('./server');
const { Store } = require('./store');

const CONFIG_PATH = path.join(__dirname, '..', 'config.json');

function main() {
    let config;
    try {
        config = loadConfig(CONFIG_PATH);
    } catch (error) {
        fail(error);
        return;
    }
    let store;
    try {
        store = new Store(config.dataDir);
        importApps(store, config.apps);
    } catch (error) {
        fail(error);
        return;
    }

    const server = createServer({ config, store });
    server.on('error', (error) => {
        fail(new Error(`cannot listen on ${config.listen.host}:${config.listen.port}: ${error.message}`));
    });
    server.listen(config.listen.port, config.listen.host, () => {
        const address = server.address();
        console.log(`listening on http://${formatHost(config.listen.host)}:${address.port}`);
        console.log(`public URL ${config.publicUrl}`);
        console.log(`data directory ${config.dataDir}`);
    });
    process.on('SIGINT', () => shutdown(server));
    process.on('SIGTERM', () => shutdown(server));
}

function shutdown(server) {
    server.close(() => process.exit(0));
    server.closeIdleConnections?.();
}

function formatHost(host) {
    return host.includes(':') ? `[${host}]` : host;
}

function fail(error) {
    console.error(`error: ${error instanceof Error ? error.message : String(error)}`);
    process.exit(1);
}

main();
