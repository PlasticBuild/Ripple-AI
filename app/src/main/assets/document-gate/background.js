// External integration draft. No document data or origins are written to extension storage.
let allowedOrigin = null;
let generation = null;
let port = null;
let assetAccess = null;

function clearPermit() {
  allowedOrigin = null;
  generation = null;
  assetAccess = null;
}
function permittedUrl(value) {
  try {
    const url = new URL(value);
    return allowedOrigin !== null && assetAccess !== null && port !== null &&
      url.protocol === 'http:' && url.origin === allowedOrigin;
  } catch (_) { return false; }
}

browser.webRequest.onBeforeRequest.addListener(details => {
  return { cancel: !permittedUrl(details.url) };
}, { urls: ['<all_urls>'] }, ['blocking']);

browser.webRequest.onBeforeSendHeaders.addListener(details => {
  // Never forward a caller-supplied credential or leak ours outside the exact owned origin.
  const headers = (details.requestHeaders || []).filter(header =>
    String(header.name).toLowerCase() !== 'x-ripple-document');
  if (permittedUrl(details.url)) headers.push({ name: 'X-Ripple-Document', value: assetAccess });
  return { requestHeaders: headers };
}, { urls: ['<all_urls>'] }, ['blocking', 'requestHeaders']);

function connect() {
  clearPermit();
  try {
    const current = browser.runtime.connectNative('ripple_document_gate');
    port = current;
    current.onMessage.addListener(value => {
      if (current !== port) return;
      if (value && value.version === 2 && value.kind === 'arm' && typeof value.origin === 'string' &&
          /^http:\/\/127\.0\.0\.1:[1-9][0-9]{0,4}$/.test(value.origin) &&
          Number(new URL(value.origin).port) <= 65535 &&
          typeof value.generation === 'string' && /^[a-f0-9]{64}$/.test(value.generation) &&
          typeof value.assetAccess === 'string' && /^doc-[a-f0-9]{64}$/.test(value.assetAccess)) {
        allowedOrigin = value.origin;
        generation = value.generation;
        assetAccess = value.assetAccess;
        current.postMessage({ version: 2, kind: 'armed', origin: allowedOrigin, generation, assetAccess });
      } else if (value && value.version === 2 && value.kind === 'disarm' && value.generation === generation) {
        clearPermit();
        current.postMessage({ version: 2, kind: 'disarmed' });
      }
    });
    current.onDisconnect.addListener(() => {
      if (current !== port) return;
      clearPermit();
      port = null;
      // Native ownership must arm a fresh port again; a reconnect never retains an origin.
      setTimeout(connect, 250);
    });
    current.postMessage({ version: 2, kind: 'gate-connected' });
  } catch (_) {
    clearPermit();
    port = null;
    setTimeout(connect, 250);
  }
}
connect();
