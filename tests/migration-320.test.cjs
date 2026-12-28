'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { test } = require('node:test');
const root = path.resolve(__dirname, '..');
const html = fs.readFileSync(path.join(root, 'web/index.html'), 'utf8');
const gt = fs.readFileSync(path.join(root, 'android/app/src/main/assets/geetest.html'), 'utf8');
const scripts = input => [...input.matchAll(/<script\b[^>]*>([\s\S]*?)<\/script\s*>/gi)].map(m => m[1]).filter(s => s.trim());

test('all inline JavaScript parses in both pages', () => {
  for (const script of scripts(html)) new vm.Script(script);
  for (const script of scripts(gt)) new vm.Script(script.replace('__CWM_GEETEST_CONFIG__', '{}'));
});

function geetest(result, throws = false) {
  let success;
  const location = { href: '' };
  const captcha = {
    appendTo() {}, onReady() {}, onError() {},
    onSuccess(fn) { success = fn; },
    getValidate() { if (throws) throw new Error('PRIVATE_THROW_FIXTURE'); return result; },
  };
  const document = {
    getElementById() { return {}; }, createElement() { return {}; },
    head: { appendChild(loader) { loader.onload(); } },
  };
  const window = { location, initGeetest(config, callback) { callback(captcha); } };
  vm.runInNewContext(scripts(gt).join('\n').replace('__CWM_GEETEST_CONFIG__', '{}'), { document, window });
  assert.equal(typeof success, 'function');
  return { complete: () => success(), location };
}

test('GT3 success sends exactly the three fields and finishes once', () => {
  const fixture = { geetest_challenge: 'opaque_k8', geetest_validate: 'opaque_8u',
    geetest_seccode: 'opaque_seccode', unrelated: 'PRIVATE_UNKNOWN_FIXTURE' };
  const run = geetest(fixture);
  run.complete();
  const url = new URL(run.location.href);
  assert.equal(url.host, 'result');
  assert.deepEqual(JSON.parse(url.searchParams.get('data')), {
    geetest_challenge: fixture.geetest_challenge, geetest_validate: fixture.geetest_validate,
    geetest_seccode: fixture.geetest_seccode,
  });
  assert.ok(!run.location.href.includes('PRIVATE_UNKNOWN_FIXTURE'));
  const first = run.location.href;
  fixture.geetest_challenge = 'changed';
  run.complete();
  assert.equal(run.location.href, first);
});

test('GT3 empty, primitive and array results immediately return an empty object', () => {
  for (const input of [undefined, null, false, true, 0, 1, '', 'text', [], ['value'], {}]) {
    const run = geetest(input);
    run.complete();
    const url = new URL(run.location.href);
    assert.equal(url.host, 'result');
    assert.deepEqual(JSON.parse(url.searchParams.get('data')), {});
  }
});

test('GT3 getValidate exceptions immediately send a redacted error callback', () => {
  const run = geetest(null, true);
  run.complete();
  assert.equal(run.location.href, 'cwm-captcha://error');
});

const esc = text => String(text).replaceAll('&', '&amp;').replaceAll('"', '&quot;')
  .replaceAll('<', '&lt;').replaceAll('>', '&gt;');
const unesc = text => text.replaceAll('&quot;', '"').replaceAll('&lt;', '<')
  .replaceAll('&gt;', '>').replaceAll('&amp;', '&');
const pimg = url => '/img?u=' + encodeURIComponent(url);
function coverMarkup(book) {
  const source = html.match(/function coverEl\(book\)\{[\s\S]*?\n\}/)[0];
  const context = { esc, pimg, icon: () => '<svg></svg>' };
  vm.createContext(context);
  vm.runInContext(source, context);
  return context.coverEl(book);
}

test('list uses w=180 while data-full and cover names preserve original values', () => {
  const cover = 'https://cover.example/a.jpg?x=1&name=%E4%B8%AD';
  const name = '书名"<&';
  const markup = coverMarkup({ cover, name });
  const attrs = Object.fromEntries([...markup.matchAll(/([\w-]+)="([^"]*)"/g)].map(m => [m[1], unesc(m[2])]));
  assert.equal(attrs['data-cover-name'], name);
  assert.equal(attrs['data-full'], pimg(cover));
  assert.equal(attrs.src, pimg(cover) + '&w=180');
  assert.equal(new URL(attrs.src, 'http://localhost').searchParams.get('u'), cover);
  assert.equal(new URL(attrs['data-full'], 'http://localhost').searchParams.has('w'), false);
  assert.equal(attrs.loading, 'lazy');
});

test('cover viewer previews and saves the full image with the existing book name', () => {
  const source = scripts(html).find(s => s.includes('var currentName=') && s.includes('window.openCoverViewer=open'));
  assert.ok(source);
  const listeners = {}, boxListeners = {}, saved = [];
  const img = { src: '', currentSrc: '', alt: '' };
  let visible = false;
  const box = {
    inert: true, setAttribute() {},
    classList: { add() { visible = true; }, remove() { visible = false; }, contains() { return visible; } },
    addEventListener(name, fn) { boxListeners[name] = fn; },
  };
  const document = {
    documentElement: { getAttribute: () => 'apk-webview' },
    getElementById: id => id === 'cover-viewer' ? box : img,
    addEventListener(name, fn) { listeners[name] = fn; },
  };
  const window = { CwmAndroid: { saveCoverImage: (url, name) => saved.push([url, name]) } };
  vm.runInNewContext(source, { document, window, toast: text => { throw new Error(text); } });
  const full = '/img?u=' + encodeURIComponent('https://cover.example/full.jpg');
  const attrs = { 'data-full': full, src: full + '&w=180' };
  const cover = { dataset: { coverName: '备用书名' }, getAttribute: key => attrs[key] || null,
    closest: () => ({ dataset: { name: '原有书名' } }) };
  const event = { target: { closest: () => cover }, stopPropagation() {}, preventDefault() {} };
  listeners.click(event);
  assert.equal(img.src, full);
  assert.equal(img.alt, '原有书名');
  boxListeners.click({ target: { closest: selector => selector === '#cover-viewer-dl' ? {} : null } });
  assert.deepEqual(saved, [[full, '原有书名']]);
  delete attrs['data-full'];
  attrs.src = full + '&legacy=1';
  listeners.click(event);
  assert.equal(img.src, attrs.src);
  // The next image can still be loading while currentSrc describes the old one.
  img.currentSrc = full;
  boxListeners.click({ target: { closest: selector => selector === '#cover-viewer-dl' ? {} : null } });
  assert.deepEqual(saved[1], [attrs.src, '原有书名']);
});

test('search debounce is 150ms and no main-version cover prefetch queue is imported', () => {
  assert.match(html, /const SHELF_SEARCH_DELAY_MS=150;/);
  assert.ok(!html.includes('_coverPrefetchTimer'));
});
