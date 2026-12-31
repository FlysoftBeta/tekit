'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');
const { compareAssets, digestNote, planGiteePublication, publishGitee } = require('../gitee-publication');
const { githubPublication, readPublicationReceipt, savePublicationReceipt } = require('../release');

const digest = 'a'.repeat(64);
const previousDigest = 'b'.repeat(64);
const tag = 'tekit-3.2.1';
const previousTag = 'tekit-3.2.0';
const assetsFor = (versionTag, code) => [
    { name: `${versionTag}-${code}.tar.zst.00`, size: 14 },
    { name: 'README.txt', size: 3 },
    { name: 'SHA256SUMS', size: 5 },
];
const expected = assetsFor(tag, 123);

function simulation() {
    const previous = { id: 1, tag_name: previousTag, body: digestNote(previousDigest) };
    let releases = [previous];
    const uploads = new Map([[previous.id, assetsFor(previousTag, 122)]]);
    const events = [];
    let interrupt = false;
    let rejectVerification = false;
    let lastId = 1;

    return {
        events,
        plan: (overwrite = false) => planGiteePublication(
            releases, tag, expected, digest, overwrite, (id) => uploads.get(id),
        ),
        async create() {
            events.push('create');
            const current = { id: ++lastId, tag_name: tag, body: digestNote(digest) };
            uploads.set(current.id, []);
            releases.push(current);
            return current;
        },
        async upload(id, asset) {
            events.push(`upload:${asset.name}`);
            uploads.get(id).push(asset);
            if (interrupt) throw new Error('connection closed after accepting an upload');
        },
        async verify(id) {
            events.push('verify');
            if (rejectVerification) throw new Error('metadata request timed out');
            assert.deepEqual(compareAssets(uploads.get(id), expected), []);
        },
        async remove(release) {
            events.push(`delete:${release.tag_name}`);
            releases = releases.filter((item) => item.id !== release.id);
        },
        tags: () => releases.map((release) => release.tag_name),
        interruptUpload: (value) => { interrupt = value; },
        failVerification: (value) => { rejectVerification = value; },
    };
}

test('Gitee resumes accepted assets and retains the previous release through an interrupted upload', async () => {
    const remote = simulation();
    remote.interruptUpload(true);
    await assert.rejects(publishGitee(remote.plan(), remote), /connection closed/);
    assert.deepEqual(remote.tags(), [previousTag, tag]);

    remote.interruptUpload(false);
    const retry = remote.plan();
    assert.equal(retry.action, 'resume');
    assert.deepEqual(retry.upload, expected.slice(1));
    await publishGitee(retry, remote);

    assert.deepEqual(remote.events, [
        'create', ...expected.map((asset) => `upload:${asset.name}`), 'verify', `delete:${previousTag}`,
    ]);
    assert.deepEqual(remote.tags(), [tag]);
});

test('Gitee retries verification without uploading the complete candidate again', async () => {
    const remote = simulation();
    remote.failVerification(true);
    await assert.rejects(publishGitee(remote.plan(), remote), /timed out/);
    assert.deepEqual(remote.tags(), [previousTag, tag]);

    remote.failVerification(false);
    const retry = remote.plan();
    assert.equal(retry.action, 'keep');
    await publishGitee(retry, remote);
    assert.deepEqual(remote.events.slice(-3), ['verify', 'verify', `delete:${previousTag}`]);
});

test('Gitee protects a complete current release during a same-tag overwrite', () => {
    const current = { id: 1, tag_name: tag, body: digestNote(previousDigest) };
    const older = { id: 2, tag_name: previousTag };
    assert.throws(() => planGiteePublication(
        [current, older], tag, expected, digest, true,
        (id) => id === current.id ? expected : assetsFor(previousTag, 122),
    ), /already has a complete package/);
    assert.throws(() => planGiteePublication(
        [current], tag, expected, digest, false, () => expected,
    ), /archive identity does not match/);
});

test('Gitee keeps a complete fallback when a same-tag replacement fails', async () => {
    const current = { id: 2, tag_name: tag, body: digestNote(previousDigest) };
    const previous = { id: 1, tag_name: previousTag };
    const plan = planGiteePublication(
        [current, previous], tag, expected, digest, true,
        (id) => id === current.id ? expected.slice(0, 1) : assetsFor(previousTag, 122),
    );
    const removed = [];
    await assert.rejects(publishGitee(plan, {
        remove: (release) => removed.push(release),
        create: () => { throw new Error('Gitee unavailable'); },
    }), /unavailable/);
    assert.deepEqual(removed, [current]);
});

test('GitHub resumes only missing assets of an interrupted publication', () => {
    const expected = [{ name: 'tekit.tar.zst', size: 15 }, { name: 'SHA256SUMS', size: 3 }];
    const release = { assets: [expected[0]] };
    assert.deepEqual(githubPublication(release, expected, true, false, tag), {
        action: 'resume', upload: [expected[1]],
    });
    assert.throws(() => githubPublication(release, expected, false, false, tag), /--overwrite/);
    assert.throws(() => githubPublication(
        { assets: [{ ...release.assets[0], size: 11 }] }, expected, true, false, tag,
    ), /size 11/);
});

test('a saved publication attempt is tied to one commit and tag', (t) => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-publication-'));
    t.after(() => fs.rmSync(root, { recursive: true, force: true }));
    const file = path.join(root, 'attempt.json');
    assert.equal(readPublicationReceipt(file, 'current-head', tag), null);

    savePublicationReceipt(file, 'current-head', tag, digest);
    assert.deepEqual(readPublicationReceipt(file, 'current-head', tag), {
        head: 'current-head', tag, digest,
    });
    assert.equal(readPublicationReceipt(file, 'other-head', tag), null);
    assert.equal(readPublicationReceipt(file, 'current-head', previousTag), null);
    assert.deepEqual(fs.readdirSync(root), ['attempt.json']);
});
