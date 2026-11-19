#!/usr/bin/env node
'use strict';

const { main } = require('./lib/cli');
const { UsageError } = require('./lib/errors');

main(process.argv.slice(2)).catch((error) => {
    if (error instanceof UsageError) {
        console.error(error.message);
        if (error.usage) {
            console.error('');
            console.error(error.usage);
        }
        process.exitCode = 2;
        return;
    }
    const message = error instanceof Error ? error.message : String(error);
    console.error(`错误: ${message}`);
    process.exitCode = 1;
});
