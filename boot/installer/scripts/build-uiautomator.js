'use strict';

const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');

const installer = path.join(__dirname, '..');
const source = path.join(installer, 'uiautomator', 'src');
const stubs = path.join(installer, 'uiautomator', 'stubs');
const output = path.join(installer, 'uiautomator', 'out');
const classes = path.join(output, 'classes');
const dex = path.join(output, 'dex');
const jar = path.join(output, 'tekit-uiautomator.jar');

function run(command, args, options = {}) {
    const result = spawnSync(command, args, { stdio: 'inherit', ...options });
    if (result.error) throw result.error;
    if (result.status !== 0) throw new Error(`${command} exited with ${result.status}`);
}

function sdkRoot() {
    const candidates = [
        process.env.ANDROID_HOME,
        process.env.ANDROID_SDK_ROOT,
        process.env.LOCALAPPDATA === undefined
            ? null
            : path.join(process.env.LOCALAPPDATA, 'Android', 'Sdk'),
    ].filter((value) => typeof value === 'string' && value !== '');
    for (const candidate of candidates) {
        if (fs.existsSync(candidate)) return candidate;
    }
    throw new Error('Android SDK not found; set ANDROID_HOME');
}

function platform() {
    const root = path.join(sdkRoot(), 'platforms');
    const candidates = fs.readdirSync(root)
        .filter((name) => name.startsWith('android-'))
        .sort()
        .reverse();
    for (const name of candidates) {
        const directory = path.join(root, name);
        if (fs.existsSync(path.join(directory, 'android.jar')) &&
            fs.existsSync(path.join(directory, 'uiautomator.jar'))) {
            return directory;
        }
    }
    throw new Error('Android SDK platform with uiautomator.jar not found');
}

function buildTools() {
    const root = path.join(sdkRoot(), 'build-tools');
    const candidates = fs.readdirSync(root).sort().reverse();
    for (const name of candidates) {
        const d8 = path.join(root, name, process.platform === 'win32' ? 'd8.bat' : 'd8');
        if (fs.existsSync(d8)) return d8;
    }
    throw new Error('d8 not found in Android build-tools');
}

function javaHome() {
    const candidates = [
        process.env.JAVA_HOME,
        'C:\\Program Files\\Android\\Android Studio\\jbr',
    ].filter((value) => typeof value === 'string' && value !== '');
    for (const candidate of candidates) {
        const javac = path.join(candidate, 'bin', process.platform === 'win32' ? 'javac.exe' : 'javac');
        if (fs.existsSync(javac)) return candidate;
    }
    throw new Error('JDK not found; set JAVA_HOME');
}

function quote(value) {
    return `"${value}"`;
}

fs.rmSync(output, { recursive: true, force: true });
fs.mkdirSync(classes, { recursive: true });
fs.mkdirSync(dex, { recursive: true });

const sdkPlatform = platform();
const java = javaHome();
process.env.JAVA_HOME = java;
const classpath = [
    path.join(sdkPlatform, 'android.jar'),
    path.join(sdkPlatform, 'uiautomator.jar'),
].join(path.delimiter);
const sourceFile = path.join(source, 'app', 'tekit', 'bootstrap', 'BootstrapUi.java');
run(path.join(java, 'bin', process.platform === 'win32' ? 'javac.exe' : 'javac'), [
    '-source', '8',
    '-target', '8',
    '-Xlint:-options',
    '-cp', classpath,
    '-sourcepath', stubs,
    '-d', classes,
    sourceFile,
]);

const classFile = path.join(classes, 'app', 'tekit', 'bootstrap', 'BootstrapUi.class');
if (!fs.existsSync(classFile)) throw new Error('uiautomator helper class was not produced');

const d8 = buildTools();
run(d8, ['--min-api', '28', '--output', dex, classFile], { shell: process.platform === 'win32' });

run(path.join(java, 'bin', process.platform === 'win32' ? 'jar.exe' : 'jar'), [
    'cf', jar, '-C', dex, '.',
]);
console.log(`uiautomator helper: ${jar}`);
