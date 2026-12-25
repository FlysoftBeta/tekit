#!/usr/bin/env node
'use strict';

// Host-side entry point of the hydrate bring-up. All work happens in pipeline.js; this file only
// parses --config and prints the result.

const { DEFAULT_CONFIG_PATH, ConfigError, loadConfig } = require('./config');
const {
    APP_PACKAGE,
    DAEMON_NAME,
    HydrateError,
    formatFailureReport,
    runHydrate,
} = require('./pipeline');

const USAGE = `Usage: node boot/hydrate/index.js [options]

Uses the installed tekit App APK (never a pushed or freshly installed one) to run the shell-side helper
app.tekit.adb.HydrateMain. The helper registers the tekit MDM row and install whitelist, unhides
and re-enables tekit, checks the storage prerequisites and submits DaemonMain hydrate through the
engineering mode. It never stops an existing daemon, grants a permission or writes daemon.sh.

Options:
  --config <path>   Hydrate config. Default: boot/config/hydrate.json.
  --help, -h        Show this help and exit.

Config fields:
  "serial"          Optional adb serial; required when more than one device is online.
  "timeouts"        Optional { deviceSec, unlockSec, hydrateSec, daemonSec }.

When the default config file is absent, hydrate uses serial=null and the default timeouts.
An explicitly passed --config path must exist.

Exit status: 0 only when every phase passes, 1 otherwise. On failure it prints the failed phase, the
error, the helper output and a filtered logcat tail.`;

class UsageError extends Error {}

function parseArgs(argv) {
    const options = { config: DEFAULT_CONFIG_PATH, help: false, configExplicit: false };
    for (let index = 0; index < argv.length; index += 1) {
        const argument = argv[index];
        const separator = argument.indexOf('=');
        const name = separator >= 0 ? argument.slice(0, separator) : argument;
        const inlineValue = separator >= 0 ? argument.slice(separator + 1) : null;
        const value = () => {
            if (inlineValue !== null) {
                return inlineValue;
            }
            index += 1;
            if (index >= argv.length) {
                throw new UsageError(`${name} needs a value`);
            }
            return argv[index];
        };
        switch (name) {
            case '--help':
            case '-h':
                options.help = true;
                break;
            case '--config':
                options.config = value();
                options.configExplicit = true;
                break;
            default:
                throw new UsageError(`unknown option: ${argument}`);
        }
    }
    if (!options.help && options.config.trim() === '') {
        throw new UsageError('--config needs a non-empty path');
    }
    return options;
}

function printSuccess(run) {
    const version = run.versionName === null
        ? '(version unknown)'
        : `${run.versionName}${run.versionCode === null ? '' : ` (versionCode ${run.versionCode})`}`;
    console.log('');
    console.log(`hydrate: success on ${run.serial}`);
    console.log(`  ${APP_PACKAGE} ${version}`);
    console.log(`  ${DAEMON_NAME} pid ${run.daemonPid}`);
}

function printFailure(error) {
    console.error('');
    console.error(formatFailureReport(error.run));
}

async function main(argv) {
    let options;
    try {
        options = parseArgs(argv);
    } catch (error) {
        console.error(`hydrate: ${error instanceof Error ? error.message : String(error)}`);
        console.error('');
        console.error(USAGE);
        return 1;
    }
    if (options.help) {
        console.log(USAGE);
        return 0;
    }
    let config;
    try {
        config = loadConfig(options.config, { useDefaultsWhenMissing: !options.configExplicit });
    } catch (error) {
        if (error instanceof ConfigError) {
            console.error(`hydrate: ${error.message}`);
            return 1;
        }
        throw error;
    }
    try {
        const run = await runHydrate({ config });
        printSuccess(run);
        return 0;
    } catch (error) {
        if (error instanceof HydrateError) {
            printFailure(error);
            return 1;
        }
        console.error(error instanceof Error ? error.stack ?? error.message : String(error));
        return 1;
    }
}

if (require.main === module) {
    main(process.argv.slice(2)).then((code) => {
        process.exitCode = code;
    });
}

module.exports = {
    main,
    parseArgs,
    printFailure,
    printSuccess,
};
