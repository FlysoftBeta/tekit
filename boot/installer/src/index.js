#!/usr/bin/env node
'use strict';

const path = require('node:path');
const { findConfigPath, loadConfig } = require('./config');
const { run } = require('./pipeline');

async function main() {
    const configPath = findConfigPath();
    const config = loadConfig();
    const dataDir = path.dirname(path.dirname(configPath));
    await run(config, { cacheDir: path.join(dataDir, 'cache', 'installer') });
}

main().catch((error) => {
    const message = error instanceof Error ? error.message : String(error);
    console.error(`错误: ${message}`);
    process.exitCode = 1;
});
