const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const calls = [];
const script = {
  HtmlService: {createHtmlOutput: () => 'unconfigured'},
  ContentService: {
    MimeType: {JSON: 'json'},
    createTextOutput: value => ({setMimeType: () => JSON.parse(value)}),
  },
  Utilities: {
    base64Decode: text => Buffer.from(text, 'base64'),
    base64Encode: data => data.toString('base64'),
  },
  UrlFetchApp: {
    fetch(url, options) {
      calls.push({url, options});
      return {getResponseCode: () => 201, getHeaders: () => ({}), getContent: () => options.payload};
    },
  },
};
const source = fs.readFileSync('app/src/main/assets/googlescript_relay.gs', 'utf8');
const firstLine = "var AUTH_KEY = '';";
assert.equal(source.split(/\r?\n/)[0], firstLine);
assert.ok(!source.includes('/*') && !source.includes('*/'), 'Keep the pasted script free of block comments');
new vm.Script(source, {filename: 'Code.gs'}).runInNewContext(script);
const post = data => script.doPost({postData: {contents: JSON.stringify(data)}});
assert.equal(post({k: script.AUTH_KEY}).e, 'not configured');
// Reproduce the only edit in the setup wizard and parse the resulting Code.gs.
const configured = source.replace(firstLine, "var AUTH_KEY = 'test';");
new vm.Script(configured, {filename: 'Code.gs'}).runInNewContext(script);
assert.equal(script.AUTH_KEY, 'test');
assert.equal(post({k: 'wrong'}).e, 'unauthorized');
const item = {k: 'test', m: 'PATCH', u: 'https://example.org/a%2Fb', b: 'AP8=',
  h: {'Content-Type': 'application/octet-stream', 'Content-Length': '9', 'X-Test': 'value'}};
assert.match(post({...item, m: 'CONNECT'}).e, /unsupported/);
assert.equal(calls.length, 0);
const response = post(item);
assert.equal(response.s, 201);
assert.equal(response.b, item.b);
assert.equal(calls[0].url, item.u);
const {options} = calls[0];
assert.equal(options.method, 'patch');
assert.equal(options.escaping, false);
assert.equal(options.contentType, item.h['Content-Type']);
assert.deepEqual(Object.keys(options.headers), ['X-Test']);
assert.equal(options.validateHttpsCertificates, true);

const probe = {k: 'test', m: 'GET', u: 'https://www.gstatic.com/generate_204'};
script.UrlFetchApp.fetch = () => ({
  getResponseCode: () => 204, getHeaders: () => ({}), getContent: () => [],
});
script.Utilities.base64Encode = () => { throw Error('Empty body should not need encoding'); };
assert.deepEqual(post(probe), {s: 204, h: {}, b: ''});
script.UrlFetchApp.fetch = () => { throw Error('quota exceeded'); };
assert.match(post(probe).e, /quota exceeded/);
