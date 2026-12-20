import * as entry from %s;
import host from 'catvod:host';
import {Spider} from 'catvod';
import {stringify} from 'assets://js/lib/net.js';
import {dialogActions} from 'assets://js/lib/dialog.js';
import {load as cheerioLoad} from 'assets://js/vendor/cheerio.min.js';

if (typeof entry.default !== 'function' || !(entry.default.prototype instanceof Spider)) throw new TypeError('Spider requires a default class extending Spider');
host.attach(createSpider(new entry.default()), dialogActions);

function createSpider(api) {
    const wrapped = Object.create(api);
    for (const name of ['homeContent', 'homeVideoContent', 'categoryContent', 'detailContent', 'searchContent', 'playerContent', 'liveContent', 'action']) bindSpiderMethod(wrapped, api, name, true);
    for (const name of ['init', 'proxy', 'manualVideoCheck', 'isVideoFormat']) bindSpiderMethod(wrapped, api, name, false);
    bindDanmaku(wrapped, api);
    return wrapped;
}

function output(value, method) {
    if (method === 'liveContent' && typeof value === 'string') return value;
    if (!value || typeof value !== 'object') throw new TypeError('Spider data must be an object or array');
    const json = stringify(value);
    if (json[0] !== '{' && json[0] !== '[') throw new TypeError('Spider data must be an object or array');
    return json;
}

function bindSpiderMethod(wrapped, api, name, serialize) {
    Object.defineProperty(wrapped, name, {
        value: async function(...args) {
            const value = await api[name](...args);
            return serialize ? output(value, name) : value;
        },
        writable: true, configurable: true, enumerable: true
    });
}

function bindDanmaku(wrapped, api) {
    const danmakus = new Map();
    wrapped.startDanmaku = async function(id, token) {
        const stop = await api.danmaku(id, item => {
            if (!item || typeof item !== 'object' || Array.isArray(item)) throw new TypeError('Danmaku must be an object');
            host.emitDanmaku(token, item);
        });
        if (typeof stop !== 'function') throw new TypeError('danmaku must return a stop function');
        danmakus.set(token, stop);
    };
    wrapped.stopDanmaku = async function(token) {
        const stop = danmakus.get(token);
        danmakus.delete(token);
        if (stop) await stop();
    };
    async function destroy() {
        const failures = [];
        for (const token of danmakus.keys()) {
            try {
                await wrapped.stopDanmaku(token);
            } catch (error) {
                failures.push(error);
            }
        }
        try {
            await api.destroy();
        } catch (error) {
            failures.push(error);
        }
        if (failures.length) throw failures[0];
    }

    Object.defineProperty(wrapped, 'destroy', {value: destroy, writable: true, configurable: true, enumerable: true});
}

// drpy 全局函数：道长源等依赖宿主提供 pdfh/pdfa/pd（原由 jar Function 桥接注入）
function parseRule(rule) {
    const parts = String(rule).split('&&');
    return {selector: parts[0].trim(), attr: (parts[1] || 'Text').trim()};
}
function pdfh(html, rule) {
    if (!html || !rule) return '';
    const {selector, attr} = parseRule(rule);
    const $ = cheerioLoad(String(html));
    const el = selector ? $(selector).first() : $.root();
    if (!el.length) return '';
    if (attr === 'Text') return el.text().trim();
    if (attr === 'Html') return el.html() || '';
    return el.attr(attr) || '';
}
function pdfa(html, rule) {
    if (!html || !rule) return [];
    const {selector} = parseRule(rule);
    const $ = cheerioLoad(String(html));
    const result = [];
    $(selector).each((i, el) => result.push($.html(el)));
    return result;
}
function pd(html, rule, baseUrl) {
    const value = pdfh(html, rule);
    if (!value) return '';
    try {
        return new URL(value, baseUrl).href;
    } catch (e) {
        return value;
    }
}
if (typeof globalThis.pdfh !== 'function') globalThis.pdfh = pdfh;
if (typeof globalThis.pdfa !== 'function') globalThis.pdfa = pdfa;
if (typeof globalThis.pd !== 'function') globalThis.pd = pd;
