#!/usr/bin/env node
'use strict';

const { loadConfig } = require('./config');
const { run } = require('./pipeline');

async function main() {
    const config = loadConfig();
    await run(config);
}

main().catch((error) => {
    const message = error instanceof Error ? error.message : String(error);
    console.error(`错误: ${message}`);
    process.exitCode = 1;
});
