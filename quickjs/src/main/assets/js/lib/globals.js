import {load as cheerioLoad} from 'assets://js/vendor/cheerio.min.js';
import host from 'catvod:host';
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

// drpy 同步请求全局：req(url, options) -> {content, headers, code}
function req(url, options = {}) {
    const result = host.reqSync(url, options);
    const obj = typeof result === 'string' ? JSON.parse(result) : result;
    if (obj && obj.content === undefined && obj.body !== undefined) obj.content = obj.body;
    return obj;
}
if (typeof globalThis.req !== 'function') globalThis.req = req;
if (typeof globalThis.request !== 'function') globalThis.request = req;
if (typeof globalThis.log !== 'function') globalThis.log = (...args) => console.log(...args);
