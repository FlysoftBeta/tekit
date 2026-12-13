#!/usr/bin/env node
'use strict';

// Host-side entry point of the ng boot installer. All work happens in pipeline.js; this file only
// parses --config and prints the result.

const path = require('node:path');

const { DEFAULT_CONFIG_PATH, ConfigError, loadConfig } = require('./config');
const {
    APP_PACKAGE,
    DAEMON_NAME,
    InstallerError,
    runInstaller,
} = require('./pipeline');

const USAGE = `Usage: node boot/installer/index.js [options]

Pushes the ng App APK (and an optional opaque appConfig) over adb, runs the shell-side bootstrap
helper app.tekit.adb.BootstrapMain, verifies app.tekit and waits for tekit-daemon. It never uses a
host shell and keeps no deployment state on the device.

Options:
  --config <path>   Installer config. Default: boot/config/installer.json
                    (ng/boot/config/installer.json in the repository).
  --help, -h        Show this help and exit.

Config fields:
  "apk"             Optional APK path. Default: <package root>/update/tekit.apk.
  "serial"          Optional adb serial; required when more than one device is online.
  "appConfig"       Optional opaque JSON value passed to the App unchanged.
  "timeouts"        Optional { deviceSec, unlockSec, pushSec, bootstrapSec, daemonSec }.

Exit status: 0 only when every phase passes, 1 otherwise. On failure the last line printed is the
diagnostics directory.`;

class UsageError extends Error {}

function parseArgs(argv) {
    const options = { config: DEFAULT_CONFIG_PATH, help: false };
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
    console.log(`installer: success on ${run.serial}`);
    console.log(`  ${APP_PACKAGE} ${version}`);
    console.log(`  ${DAEMON_NAME} pid ${run.daemonPid}`);
    console.log(`  summary: ${path.join(run.outDir, 'summary.json')}`);
}

function printFailure(error) {
    console.error('');
    console.error(`installer: failed at ${error.run.failedPhase ?? 'setup'}`);
    console.error(error.message);
    console.error(`installer: diagnostics: ${error.outDir}`);
}

async function main(argv) {
    let options;
    try {
        options = parseArgs(argv);
    } catch (error) {
        console.error(`installer: ${error instanceof Error ? error.message : String(error)}`);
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
        config = loadConfig(options.config);
    } catch (error) {
        if (error instanceof ConfigError) {
            console.error(`installer: ${error.message}`);
            return 1;
        }
        throw error;
    }
    try {
        const run = await runInstaller({ config });
        printSuccess(run);
        return 0;
    } catch (error) {
        if (error instanceof InstallerError) {
            printFailure(error);
            return 1;
        }
        console.error(error instanceof Error ? error.stack ?? error.message : String(error));
        return 1;
    }
}

main(process.argv.slice(2)).then((code) => {
    process.exitCode = code;
});
