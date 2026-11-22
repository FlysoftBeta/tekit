#!/usr/bin/env node
'use strict';

// Reads `<data>/config/server.json`, scans `<data>/server/apps` into the catalog
// and then serves HTTP. There are no command-line arguments.

const path = require('node:path');
const { loadConfigFromSearch } = require('./config');
const { SELF_PACKAGE } = require('./constants');
const { createServer } = require('./server');
const { Store } = require('./store');

function main() {
    let config;
    let store;
    try {
        config = loadConfigFromSearch();
        store = new Store(config.dataDir);
        if (store.latest(SELF_PACKAGE) === undefined) {
            throw new Error(
                `catalog has no ${SELF_PACKAGE} APK; expected ${path.join(
                    store.appsDir, SELF_PACKAGE,
                )}${path.sep}*.apk`,
            );
        }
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
        console.log(`config ${config.configPath}`);
        console.log(`data directory ${config.dataDir}`);
        const apps = store.catalog().apps.map((app) => app.packageName);
        console.log(`catalog ${apps.length} package(s): ${apps.length === 0 ? '(none)' : apps.join(', ')}`);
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
