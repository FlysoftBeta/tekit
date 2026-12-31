'use strict';

function digestNote(digest) {
    return `Tekit archive SHA-256: ${digest}`;
}

function inspectAssets(actual, expected) {
    const missing = [];
    const conflicts = [];
    for (const wanted of expected) {
        const matches = actual.filter((asset) => asset.name === wanted.name);
        if (matches.length === 0) {
            missing.push(wanted);
        } else if (matches.length > 1) {
            conflicts.push(`duplicate ${wanted.name}`);
        } else {
            const found = matches[0];
            if (Number(found.size) !== wanted.size) {
                conflicts.push(`${wanted.name}: size ${found.size}, expected ${wanted.size}`);
            }
            if (found.state !== undefined && found.state !== 'uploaded') {
                conflicts.push(`${wanted.name}: state ${found.state}`);
            }
        }
    }
    return { missing, conflicts };
}

function compareAssets(actual, expected) {
    const { missing, conflicts } = inspectAssets(actual, expected);
    return [...missing.map((asset) => `missing ${asset.name}`), ...conflicts];
}

/** Recognizes the volume layout of a complete package at the current tag. */
function hasCompletePackage(release, assets) {
    const names = [...new Set(assets
        .filter((asset) => Number(asset.size) > 0 && (asset.state === undefined || asset.state === 'uploaded'))
        .map((asset) => asset.name))];
    const first = names.find((name) => name.startsWith(`${release.tag_name}-`) && name.endsWith('.tar.zst.00'));
    if (!first || !names.includes('SHA256SUMS') || !names.includes('README.txt')) return false;
    const prefix = first.slice(0, -2);
    const parts = names.filter((name) => name.startsWith(prefix)).sort();
    return parts.every((name, index) => name === `${prefix}${String(index).padStart(2, '0')}`);
}

function planGiteePublication(releases, tag, assets, digest, overwrite, listAssets) {
    const current = releases.find((release) => release.tag_name === tag);
    const previous = releases.filter((release) => release.tag_name !== tag);
    if (!current) return { action: 'create', previous, upload: assets };

    const attachments = listAssets(current.id);
    const { missing, conflicts } = inspectAssets(attachments, assets);
    const marker = /^Tekit archive SHA-256: ([0-9a-f]{64})\s*$/m.exec(current.body ?? '')?.[1];
    if (conflicts.length === 0) {
        if (missing.length === 0 && (marker === digest || !marker)) {
            return { action: 'keep', current, previous, upload: [] };
        }
        if (marker === digest) return { action: 'resume', current, previous, upload: missing };
    }
    if (attachments.length === 0) return { action: 'replace', current, previous, upload: assets };
    if (!overwrite) {
        const mismatch = conflicts.length > 0 ? conflicts.join('; ') : 'archive identity does not match';
        throw new Error(`Gitee release ${tag} cannot be resumed (${mismatch}); rerun with --overwrite to replace it`);
    }
    if (hasCompletePackage(current, attachments)) {
        throw new Error(`Gitee release ${tag} already has a complete package; publish a new version to replace it`);
    }
    return { action: 'replace', current, previous, upload: assets };
}

/** Prunes superseded releases after the target's complete package is visible. */
async function publishGitee(plan, { create, upload, verify, remove }) {
    let target = plan.current;
    if (plan.action === 'replace') await remove(target);
    if (plan.action === 'create' || plan.action === 'replace') target = await create();
    for (const asset of plan.upload) await upload(target.id, asset);
    await verify(target.id);
    for (const release of plan.previous) await remove(release);
    return target;
}

module.exports = { compareAssets, digestNote, planGiteePublication, publishGitee };
