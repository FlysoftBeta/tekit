'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');
const { buildPackageOutput } = require('../package-output');

function fixture(t) {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-package-output-'));
    t.after(() => fs.rmSync(root, { recursive: true, force: true }));
    const output = path.join(root, 'out');
    fs.mkdirSync(output);
    fs.writeFileSync(path.join(output, 'tekit-previous.tar.zst'), 'verified old package');
    fs.writeFileSync(path.join(output, 'SHA256SUMS'), 'old checksums');
    fs.writeFileSync(path.join(output, 'notes.txt'), 'operator notes');
    return output;
}

function prepare(candidate) {
    fs.writeFileSync(path.join(candidate, 'tekit-current.tar.zst'), 'verified new package');
    fs.writeFileSync(path.join(candidate, 'SHA256SUMS'), 'new checksums');
    fs.mkdirSync(path.join(candidate, 'volumes'));
    fs.writeFileSync(path.join(candidate, 'volumes', 'tekit-current.tar.zst.00'), 'new volume');
    return 'new';
}

function read(output, filename) {
    return fs.readFileSync(path.join(output, filename), 'utf8');
}

test('promotes the verified set and retains unrelated output files', (t) => {
    const output = fixture(t);
    assert.equal(buildPackageOutput(output, (candidate) => {
        const result = prepare(candidate);
        assert.equal(read(output, 'tekit-previous.tar.zst'), 'verified old package');
        return result;
    }), 'new');
    assert.deepEqual(fs.readdirSync(output).sort(), [
        'SHA256SUMS', 'notes.txt', 'tekit-current.tar.zst', 'volumes',
    ]);
    assert.equal(read(output, 'SHA256SUMS'), 'new checksums');
    assert.equal(read(output, 'notes.txt'), 'operator notes');
});

test('a verification failure leaves the verified set in place and can be retried', (t) => {
    const output = fixture(t);
    assert.throws(() => buildPackageOutput(output, (candidate) => {
        prepare(candidate);
        throw new Error('checksum mismatch');
    }), /checksum mismatch/);
    assert.equal(read(output, 'tekit-previous.tar.zst'), 'verified old package');
    assert.equal(read(output, 'SHA256SUMS'), 'old checksums');
    assert.deepEqual(fs.readdirSync(path.dirname(output)), ['out']);
    assert.equal(buildPackageOutput(output, prepare), 'new');
});

test('a failed promotion restores the old set', (t) => {
    const output = fixture(t);
    const rename = fs.renameSync;
    t.mock.method(fs, 'renameSync', (source, target) => {
        if (path.basename(source).startsWith('.out-candidate-')) throw new Error('output is busy');
        return rename(source, target);
    });
    assert.throws(() => buildPackageOutput(output, prepare), /output is busy/);
    assert.equal(read(output, 'tekit-previous.tar.zst'), 'verified old package');
    assert.equal(read(output, 'SHA256SUMS'), 'old checksums');
    assert.deepEqual(fs.readdirSync(path.dirname(output)), ['out']);
});

test('a transient Windows file lock does not discard a verified candidate', (t) => {
    const output = fixture(t);
    const rename = fs.renameSync;
    let locked = true;
    t.mock.method(fs, 'renameSync', (source, target) => {
        if (locked && path.basename(source).startsWith('.out-candidate-')) {
            locked = false;
            throw Object.assign(new Error('candidate is being scanned'), { code: 'EPERM' });
        }
        return rename(source, target);
    });
    assert.equal(buildPackageOutput(output, prepare), 'new');
    assert.equal(read(output, 'tekit-current.tar.zst'), 'verified new package');
});

test('restores a previous set left between the two directory moves', (t) => {
    const output = fixture(t);
    fs.renameSync(output, `${output}.previous`);
    assert.throws(() => buildPackageOutput(output, () => {
        assert.equal(read(output, 'tekit-previous.tar.zst'), 'verified old package');
        throw new Error('cannot prepare');
    }), /cannot prepare/);
    assert.deepEqual(fs.readdirSync(path.dirname(output)), ['out']);
});

test('a second packager leaves the first candidate and current output alone', (t) => {
    const output = fixture(t);
    buildPackageOutput(output, (candidate) => {
        assert.throws(() => buildPackageOutput(output, prepare), /release work is locked/);
        assert.equal(read(output, 'tekit-previous.tar.zst'), 'verified old package');
        return prepare(candidate);
    });
    assert.equal(read(output, 'tekit-current.tar.zst'), 'verified new package');
});
