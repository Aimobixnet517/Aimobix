/**
 * Aimobix — Google Apps Script Relay  (our own implementation)
 *
 * Deploy once in YOUR OWN free Google account and every HTTPS request the app
 * carries is executed HERE, inside Google's network. Your ISP only ever sees
 * TLS to a Google frontend with SNI = a Google domain.
 *
 * DEPLOYMENT
 *   1. Go to https://script.google.com → New project
 *   2. Delete the default code, paste this entire file
 *   3. Change AUTH_KEY below to your own strong secret (letters+digits)
 *   4. Save → Deploy → New deployment → type: Web app
 *        Execute as: Me   |   Who has access: Anyone
 *   5. Authorize when Google asks (Advanced → Go to … (unsafe) → Allow)
 *   6. Copy the Deployment ID (the AKfyc… part of the /exec URL)
 *      and paste it into the app together with the same AUTH_KEY.
 *
 * PROTOCOL (device ⇄ this app) — JSON in, JSON out:
 *   Single: POST { k, m, u, h, b? }           → { s, h, b }
 *   Batch : POST { k, q: [ {m,u,h,b?}, … ] }  → { q: [ {s,h,b} | {e}, … ] }
 *     k = AUTH_KEY, m = HTTP method, u = target URL,
 *     h = request headers (object), b = base64 request body (optional),
 *     s = upstream status, h = upstream headers (object), b = base64 body.
 *   Anything else ("e" in the reply) is an error with a human message.
 *
 * Notes
 *   - UrlFetchApp.fetchAll runs the batch IN PARALLEL inside Google.
 *   - Redirects are NOT followed here — the device-side client sees the 30x
 *     and decides itself (no surprise method downgrades).
 *   - HEAD/OPTIONS/etc. are coerced by UrlFetchApp; send "m": "GET" instead.
 *   - Non-HTTP protocols cannot be relayed; other TCP ports may connect directly.
 *   - Consumer accounts: ~20,000 UrlFetchApp calls per day. Quotas are per user.
 */

var AUTH_KEY = 'CHANGE_ME_TO_A_STRONG_SECRET';

var DECOY_HTML = '<!DOCTYPE html><html><head><title>Web App</title></head>' +
  '<body><p>This Apps Script web app is not configured.</p></body></html>';

function doGet() {
  // Scanners probe with GET. A boring placeholder reveals nothing.
  return HtmlService.createHtmlOutput(DECOY_HTML);
}

function doPost(e) {
  var req;
  try {
    req = JSON.parse(e.postData.contents);
  } catch (err) {
    return _decoy();
  }
  if (!AUTH_KEY || AUTH_KEY === 'CHANGE_ME_TO_A_STRONG_SECRET') return _decoy();
  if (!req || req.k !== AUTH_KEY) return _json({ e: 'unauthorized' });

  try {
    if (Object.prototype.toString.call(req.q) === '[object Array]') {
      return _json({ q: _fetchAll(req.q) });
    }
    return _json(_fetchOne(req));
  } catch (err) {
    return _json({ e: 'relay error: ' + String(err) });
  }
}

function _decoy() {
  return HtmlService.createHtmlOutput(DECOY_HTML);
}

function _json(obj) {
  return ContentService.createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}

function _isHttpUrl(u) {
  return typeof u === 'string' && /^https?:\/\//i.test(u);
}

function _buildOptions(item) {
  var method = String(item.m || 'GET').toUpperCase();
  if (!/^(GET|POST|PUT|PATCH|DELETE)$/.test(method)) throw new Error('unsupported method');
  var opts = {
    method: method.toLowerCase(),
    headers: {},
    escaping: false,
    muteHttpExceptions: true,
    followRedirects: false,
    validateHttpsCertificates: true,
  };
  // Preserve encoded API query strings and binary/JSON upload types.
  Object.keys(item.h || {}).forEach(function (name) {
    var lower = name.toLowerCase();
    if (/^(host|connection|content-length|transfer-encoding|accept-encoding|expect)$/.test(lower)) return;
    if (lower === 'content-type') opts.contentType = String(item.h[name]);
    else opts.headers[name] = String(item.h[name]);
  });
  if (item.b) {
    try {
      opts.payload = Utilities.base64Decode(String(item.b));
    } catch (e) {
      throw new Error('bad base64 body');
    }
  }
  return opts;
}

function _fetchOne(item) {
  if (!_isHttpUrl(item.u)) return { e: 'bad url' };
  try {
    var resp = UrlFetchApp.fetch(item.u, _buildOptions(item));
    return {
      s: resp.getResponseCode(),
      h: _headers(resp),
      b: Utilities.base64Encode(resp.getContent()),
    };
  } catch (err) {
    return { e: 'fetch failed: ' + String(err) };
  }
}

function _fetchAll(items) {
  var out = new Array(items.length);
  var args = [];
  var index = [];
  for (var i = 0; i < items.length; i++) {
    var item = items[i];
    if (!item || typeof item !== 'object' || !_isHttpUrl(item.u)) {
      out[i] = { e: 'bad item' };
      continue;
    }
    try {
      var opts = _buildOptions(item);
      opts.url = item.u;
      args.push(opts);
      index.push(i);
    } catch (err) {
      out[i] = { e: String(err) };
    }
  }
  if (args.length === 0) return out;
  try {
    var responses = UrlFetchApp.fetchAll(args);
    for (var j = 0; j < responses.length; j++) {
      var resp = responses[j];
      out[index[j]] = {
        s: resp.getResponseCode(),
        h: _headers(resp),
        b: Utilities.base64Encode(resp.getContent()),
      };
    }
  } catch (err) {
    // fetchAll is atomic; degrade to per-item fetch for GET-only so a single
    // poisoned URL cannot zero the whole batch.
    for (var k = 0; k < index.length; k++) {
      var it = items[index[k]];
      if (String(it.m || 'GET').toUpperCase() === 'GET') {
        out[index[k]] = _fetchOne(it);
      } else {
        out[index[k]] = { e: 'batch failed: ' + String(err) };
      }
    }
  }
  return out;
}

function _headers(resp) {
  var h = {};
  var raw = resp.getHeaders();
  for (var key in raw) {
    if (!Object.prototype.hasOwnProperty.call(raw, key)) continue;
    var lower = String(key).toLowerCase();
    // Pass everything through, including set-cookie. If Google joined duplicates
    // with ", " some browsers misparse Expires dates — but dropping the header
    // would break sign-in entirely, which is strictly worse.
    h[lower] = String(raw[key]);
  }
  return h;
}
