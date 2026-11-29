#!/usr/bin/env node
'use strict';

const { spawnSync } = require('node:child_process');
const fs = require('node:fs');
const path = require('node:path');

const root = __dirname;
const target = (process.argv[2] ?? 'all').toLowerCase();

function run(command, args, cwd) {
    const result = spawnSync(command, args, { cwd, stdio: 'inherit' });
    if (result.error) throw result.error;
    if (result.status !== 0) throw new Error(`${command} exited with ${result.status}`);
}

function buildAndroid() {
    const android = path.join(root, 'android');
    if (process.platform === 'win32') {
        run('cmd.exe', ['/d', '/s', '/c', '.\\gradlew.bat :app:assembleRelease'], android);
    } else {
        run('./gradlew', [':app:assembleRelease'], android);
    }
}

function buildBoot() {
    if (!fs.existsSync(path.join(root, 'boot', 'node_modules', 'vite', 'bin', 'vite.js'))) {
        throw new Error('boot dependencies are missing; run: cd boot && pnpm install');
    }
    run(process.execPath, [path.join(root, 'boot', 'scripts', 'build.js')], root);
}

function packageRelease() {
    run(process.execPath, [path.join(root, 'tools', 'release', 'package.js')], root);
}

function packageUpdate() {
    run(process.execPath, [path.join(root, 'tools', 'release', 'update-package.js')], root);
}

switch (target) {
    case 'android':
        buildAndroid();
        break;
    case 'boot':
        buildBoot();
        break;
    case 'package':
        packageUpdate();
        packageRelease();
        break;
    case 'update':
        packageUpdate();
        break;
    case 'all':
        buildAndroid();
        buildBoot();
        packageUpdate();
        packageRelease();
        break;
    default:
        console.error('usage: node build.js [android|boot|package|update|all]');
        process.exit(2);
}
