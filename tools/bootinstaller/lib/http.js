'use strict';

const crypto = require('node:crypto');
const fs = require('node:fs');
const http = require('node:http');
const https = require('node:https');
const { pipeline } = require('node:stream/promises');

const USER_AGENT = 'tekit-bootinstaller/0.1.0';
const DEFAULT_REQUEST_TIMEOUT_MS = 30_000;
const DEFAULT_DOWNLOAD_TIMEOUT_MS = 300_000;
const MAX_ERROR_BODY_BYTES = 64 * 1024;

function snippet(text, maxChars = 300) {
    const compact = text.replace(/\s+/g, ' ').trim();
    if (compact.length <= maxChars) {
        return compact;
    }
    return `${compact.slice(0, maxChars)}…`;
}

function requestLibrary(url) {
    if (url.protocol === 'http:') {
        return http;
    }
    if (url.protocol === 'https:') {
        return https;
    }
    return null;
}

function parseUrl(url) {
    try {
        return new URL(url);
    } catch {
        throw new Error(`URL 不合法: ${url}`);
    }
}

function encodeBody(body) {
    if (body === null || body === undefined) {
        return null;
    }
    if (Buffer.isBuffer(body)) {
        return body;
    }
    if (typeof body === 'string') {
        return Buffer.from(body, 'utf8');
    }
    return Buffer.from(JSON.stringify(body), 'utf8');
}

/** One HTTP request; resolves with the full body as a Buffer. */
function request({
    method = 'GET',
    url,
    headers = {},
    body = null,
    timeoutMs = DEFAULT_REQUEST_TIMEOUT_MS,
}) {
    let target;
    try {
        target = parseUrl(url);
    } catch (error) {
        return Promise.reject(error);
    }
    const library = requestLibrary(target);
    if (library === null) {
        return Promise.reject(new Error(`不支持的 URL 协议: ${target.protocol}（${url}）`));
    }
    const requestHeaders = { 'User-Agent': USER_AGENT, ...headers };
    const payload = encodeBody(body);
    if (payload !== null) {
        requestHeaders['Content-Length'] = String(payload.length);
    }
    return new Promise((resolve, reject) => {
        let settled = false;
        const fail = (error) => {
            if (settled) {
                return;
            }
            settled = true;
            reject(error);
        };
        const req = library.request(target, { method, headers: requestHeaders }, (res) => {
            const chunks = [];
            res.on('data', (chunk) => {
                chunks.push(chunk);
            });
            res.on('end', () => {
                if (settled) {
                    return;
                }
                settled = true;
                resolve({ status: res.statusCode, headers: res.headers, body: Buffer.concat(chunks) });
            });
            res.on('error', (error) => {
                fail(new Error(`读取响应失败: ${method} ${url}: ${error.message}`));
            });
        });
        req.setTimeout(timeoutMs, () => {
            req.destroy(new Error(`请求超时（${timeoutMs} ms）`));
        });
        req.on('error', (error) => {
            fail(new Error(`HTTP 请求失败: ${method} ${url}: ${error.message}`));
        });
        if (payload !== null) {
            req.write(payload);
        }
        req.end();
    });
}

function formatServerFailure(status, options, responseText) {
    let parsed = null;
    try {
        parsed = JSON.parse(responseText);
    } catch {
        // server 错误响应体不保证是 JSON；下面按原文给出。
    }
    const method = options.method ?? 'GET';
    if (parsed !== null && typeof parsed === 'object' && typeof parsed.error === 'string') {
        const message = typeof parsed.message === 'string' && parsed.message !== '' ? `: ${parsed.message}` : '';
        return `server 请求失败（HTTP ${status}）: ${method} ${options.url}\n${parsed.error}${message}`;
    }
    return `server 请求失败（HTTP ${status}）: ${method} ${options.url}\n响应: ${snippet(responseText)}`;
}

async function requestJson(options) {
    const response = await request(options);
    const text = response.body.toString('utf8');
    if (response.status < 200 || response.status >= 300) {
        throw new Error(formatServerFailure(response.status, options, text));
    }
    try {
        return JSON.parse(text);
    } catch (error) {
        throw new Error(`server 响应不是合法 JSON（HTTP ${response.status}）: ${error.message}\n响应: ${snippet(text)}`);
    }
}

/**
 * Stream one download to `destPath` and return its md5 and size. The caller owns
 * `destPath` and is responsible for removing it; the file is only expected to
 * live inside the installer's temporary staging directory.
 */
function downloadToFile({
    url,
    destPath,
    headers = {},
    timeoutMs = DEFAULT_DOWNLOAD_TIMEOUT_MS,
}) {
    let target;
    try {
        target = parseUrl(url);
    } catch (error) {
        return Promise.reject(error);
    }
    const library = requestLibrary(target);
    if (library === null) {
        return Promise.reject(new Error(`不支持的 URL 协议: ${target.protocol}（${url}）`));
    }
    const requestHeaders = { 'User-Agent': USER_AGENT, ...headers };
    return new Promise((resolve, reject) => {
        let settled = false;
        const fail = (error) => {
            if (settled) {
                return;
            }
            settled = true;
            reject(error);
        };
        const req = library.request(target, { method: 'GET', headers: requestHeaders }, (res) => {
            if (res.statusCode !== 200) {
                const chunks = [];
                let read = 0;
                res.on('data', (chunk) => {
                    if (read < MAX_ERROR_BODY_BYTES) {
                        chunks.push(chunk);
                        read += chunk.length;
                    }
                });
                res.on('end', () => {
                    fail(new Error(`下载 APK 失败（HTTP ${res.statusCode}）: ${url}\n响应: ${snippet(Buffer.concat(chunks).toString('utf8'))}`));
                });
                res.on('error', (error) => {
                    fail(new Error(`读取下载响应失败: ${url}: ${error.message}`));
                });
                return;
            }
            const hash = crypto.createHash('md5');
            let size = 0;
            res.on('data', (chunk) => {
                hash.update(chunk);
                size += chunk.length;
            });
            pipeline(res, fs.createWriteStream(destPath)).then(() => {
                if (settled) {
                    return;
                }
                settled = true;
                resolve({ md5: hash.digest('hex'), size });
            }).catch((error) => {
                fail(new Error(`写入 APK 文件失败: ${destPath}: ${error.message}`));
            });
        });
        req.setTimeout(timeoutMs, () => {
            req.destroy(new Error(`下载超时（${timeoutMs} ms）`));
        });
        req.on('error', (error) => {
            fail(new Error(`下载 APK 失败: ${url}: ${error.message}`));
        });
        req.end();
    });
}

module.exports = {
    downloadToFile,
    request,
    requestJson,
};
