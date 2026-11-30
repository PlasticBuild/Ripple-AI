/* Ripple-owned visual document adapter. No engine implementation is replaced.
 * Inject before page/viewer scripts. Native origin gate remains authoritative.
 * Copyright Ripple contributors; integration with the bundled AGPL tool pages.
 */
(function (root, factory) {
  'use strict';
  const api = factory();
  if (typeof module === 'object' && module.exports) module.exports = api;
  else {
    try { api.install(root); }
    catch (_) { const unavailable = function () {
      const p = root.document.createElement('p');
      p.textContent = 'This document tools session is unavailable. Close it and try again.';
      p.setAttribute('role', 'alert'); root.document.body.prepend(p);
    }; if (root.document.readyState === 'loading') root.document.addEventListener('DOMContentLoaded',unavailable,{once:true});else unavailable(); }
  }
})(globalThis, function () {
  'use strict';
  const ROUTES = Object.freeze(['add-attachments','add-page-labels','add-stamps','bates-numbering',
    'bookmark','change-permissions','compare-pdfs','digital-sign-pdf','duplex-collate',
    'edit-attachments','edit-pdf','edit-pdf-text','extract-attachments','extract-tables',
    'form-creator','form-filler','organize-pdf','pdf-layers','pdf-multi-tool','pdf-to-bmp',
    'pdf-to-cbz','pdf-to-json','pdf-to-tiff','pdf-workflow','prepare-pdf-for-ai','psd-to-pdf',
    'remove-restrictions','rotate-custom','sign-pdf','text-color','timestamp-pdf','validate-signature-pdf']);
  const VIEWERS = Object.freeze({
    'add-stamps': '/pdfjs-annotation-viewer/web/viewer.html',
    'form-filler': '/pdfjs-viewer/viewer.html', 'sign-pdf': '/pdfjs-viewer/viewer.html'
  });
  const LIMITS = Object.freeze({ files: 6, fileBytes: 12582912, totalBytes: 25165824, jsonBytes: 16384 });
  const CANCELLED = () => new DOMException('Document tools cancelled.', 'AbortError');
  const object = v => v !== null && typeof v === 'object' && !Array.isArray(v);
  const exactKeys = (v, names) => object(v) && Object.keys(v).every(k => names.includes(k));
  function safeName(value) {
    return String(value).normalize('NFKC').replace(/[\\/<>:"|?*\u0000-\u001f\u007f]/g, '_')
      .replace(/^\.+/, '').trim().slice(0, 160) || 'document';
  }
  function localOrigin(value) {
    const u = new URL(value);
    if (u.protocol !== 'http:' || u.hostname !== '127.0.0.1' || !u.port || u.username || u.password ||
        u.pathname !== '/' || u.search || u.hash) throw new Error('Invalid local document origin.');
    return u.origin;
  }
  function validateConfig(v) {
    if (!exactKeys(v, ['version','job','route','title','theme','limits']) || v.version !== 1 ||
        !/^[a-f0-9]{64}$/.test(v.job) || !ROUTES.includes(v.route) || v.route === 'timestamp-pdf' ||
        typeof v.title !== 'string' || !v.title.trim() || v.title.length > 160 ||
        !exactKeys(v.limits, ['files','fileBytes','totalBytes']) ||
        Object.keys(v.limits).length !== 3 || Object.keys(v.limits).some(k => v.limits[k] !== LIMITS[k]) ||
        !exactKeys(v.theme, ['background','surface','text','muted','accent','border','dark']) ||
        Object.keys(v.theme).length !== 7 || typeof v.theme.dark !== 'boolean' ||
        Object.entries(v.theme).some(([k,x]) => k !== 'dark' && (typeof x !== 'string' || !/^#[a-f0-9]{6}$/i.test(x)))) {
      throw new Error('Invalid document tools configuration.');
    }
    return Object.freeze({ ...v, theme: Object.freeze({ ...v.theme }), limits: Object.freeze({ ...v.limits }) });
  }
  function validatePlan(v, config) {
    if (!exactKeys(v, ['version','id','returnUrl','steps','inputs','mode','visual']) || v.version !== 1 ||
        v.mode !== 'visual' || !exactKeys(v.visual, ['route','title','allowCloseWithoutExport']) || v.visual.route !== config.route ||
        v.visual.title !== config.title || v.visual.allowCloseWithoutExport !== true || typeof v.id !== 'string' || !/^[a-zA-Z0-9_-]{1,80}$/.test(v.id) ||
        typeof v.returnUrl !== 'string' || !/^ripplejob[a-f0-9]{32}:\/\/result\?nonce=[a-f0-9]{64}$/.test(v.returnUrl) ||
        !Array.isArray(v.steps) || v.steps.length !== 1 || !exactKeys(v.steps[0],['tool','params']) ||
        v.steps[0].tool !== config.route || !object(v.steps[0].params) || Object.keys(v.steps[0].params).length !== 0 ||
        !Array.isArray(v.inputs) || v.inputs.length > LIMITS.files ||
        (v.inputs.length === 0 && !['form-creator','pdf-workflow'].includes(config.route))) throw new Error('Invalid visual task.');
    let sum = 0; const seen = new Set();
    const inputs = v.inputs.map(x => {
      if (!exactKeys(x, ['id','name','mime','bytes']) || typeof x.id !== 'string' || !/^[0-5]$/.test(x.id) || seen.has(x.id) ||
          typeof x.name !== 'string' || !x.name || x.name.length > 256 || typeof x.mime !== 'string' ||
          !/^[a-zA-Z0-9.+-]+\/[a-zA-Z0-9.+-]+$/.test(x.mime) || !Number.isInteger(x.bytes) ||
          x.bytes < 1 || x.bytes > LIMITS.fileBytes) throw new Error('Invalid attached file.');
      sum += x.bytes; seen.add(x.id); return Object.freeze({ ...x, name: safeName(x.name) });
    });
    if (sum > LIMITS.totalBytes) throw new Error('Too many attached bytes.');
    return Object.freeze({ returnUrl: v.returnUrl, inputs: Object.freeze(inputs) });
  }
  async function readBounded(response, maximum, signal) {
    if (!response.ok) throw new Error('Document tools session unavailable.');
    const length = response.headers.get('Content-Length');
    if (length && (!/^\d+$/.test(length) || Number(length) > maximum)) throw new Error('Document response too large.');
    const reader = response.body && response.body.getReader();
    if (!reader) throw new Error('Document response missing.');
    const parts = []; let size = 0;
    try {
      while (true) {
        if (signal && signal.aborted) throw CANCELLED();
        const r = await reader.read(); if (r.done) break;
        size += r.value.byteLength; if (size > maximum) throw new Error('Document response too large.');
        parts.push(r.value);
      }
    } catch (e) { await reader.cancel().catch(() => {}); throw e; }
    finally { reader.releaseLock(); }
    const bytes = new Uint8Array(size); let offset = 0;
    for (const part of parts) { bytes.set(part, offset); offset += part.length; } return bytes;
  }
  function accepts(file, accept) {
    const values = String(accept || '').toLowerCase().split(',').map(s => s.trim()).filter(Boolean);
    if (!values.length) return true;
    return values.some(x => x.startsWith('.') ? file.name.toLowerCase().endsWith(x) :
      x.endsWith('/*') ? file.type.toLowerCase().startsWith(x.slice(0, -1)) : file.type.toLowerCase() === x);
  }
  function mimeFor(name, type) {
    const ext = name.split('.').pop().toLowerCase();
    return ({ pdf:'application/pdf',zip:'application/zip',json:'application/json',txt:'text/plain',
      csv:'text/csv',md:'text/markdown',png:'image/png',jpg:'image/jpeg',jpeg:'image/jpeg',
      svg:'image/svg+xml',webp:'image/webp',tiff:'image/tiff',tif:'image/tiff',bmp:'image/bmp',
      cbz:'application/vnd.comicbook+zip' })[ext] || (/^[a-zA-Z0-9.+-]+\/[a-zA-Z0-9.+-]+$/.test(type || '') ? type : 'application/octet-stream');
  }
  class Controller {
    constructor(config, origin, deps = {}) {
      this.config = validateConfig(config); this.origin = localOrigin(origin);
      this.request = deps.request || fetch; this.crypto = deps.crypto || crypto;
      this.File = deps.File || File; this.navigate = deps.navigate || (() => {});
      this.changed = deps.changed || (() => {}); this.abort = new AbortController();
      this.retired = false; this.returning = false; this.completed = false;
      this.files = []; this.outputs = []; this.reserved = 0; this.reservedBytes = 0;
      this.queue = Promise.resolve(); this.failed = false; this.loading = null;
    }
    active() { if (this.retired || this.abort.signal.aborted) throw CANCELLED(); }
    notify(message) { this.changed({ message, outputs: this.outputs.map(x => ({ ...x })), busy: this.returning,
      canCloseWithoutExport: this.reserved === 0 && !this.returning && !this.retired }); }
    async call(path, options = {}, detached = false) {
      if (!/^(plan|inputs\/[0-5]|outputs\/[0-5](?:\?[^#]*)?|complete|fail|progress)$/.test(path)) throw new Error('Invalid endpoint.');
      if (!detached) this.active();
      const headers = new Headers(options.headers); headers.set('X-Ripple-Job', this.config.job);
      const timeout = detached ? new AbortController() : null;
      const timer = timeout ? setTimeout(() => timeout.abort(), 2000) : null;
      try {
        const { maximum = LIMITS.jsonBytes, ...requestOptions } = options;
        const response = await this.request(`${this.origin}/_ripple/job/${this.config.job}/${path}`, {
          ...requestOptions, headers, credentials:'omit',cache:'no-store',redirect:'error',referrerPolicy:'no-referrer',
          signal: timeout ? timeout.signal : this.abort.signal
        });
        if (!response.ok) throw new Error('Document tools session unavailable.');
        return await readBounded(response, maximum, timeout ? timeout.signal : this.abort.signal);
      } finally { if (timer !== null) clearTimeout(timer); }
    }
    async json(path, body, detached = false) {
      const bytes = JSON.stringify(body); if (new TextEncoder().encode(bytes).length > LIMITS.jsonBytes) throw new Error('Metadata too large.');
      const data = await this.call(path, { method:'POST',headers:{'Content-Type':'application/json'},body:bytes }, detached);
      if (!object(JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(data)))) throw new Error('Invalid response.');
    }
    load() {
      if (this.loading) return this.loading;
      this.loading = (async () => {
        const bytes = await this.call('plan'); this.active();
        this.plan = validatePlan(JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(bytes)), this.config);
        const files = [];
        for (const input of this.plan.inputs) {
          const data = await this.call(`inputs/${input.id}`, { maximum:input.bytes }); this.active();
          if (data.length !== input.bytes) throw new Error('Attached file changed.');
          files.push(new this.File([data], input.name, { type:input.mime }));
        }
        this.active(); this.files = files; this.notify('Choose attached files, then use the tool.'); return files;
      })();
      return this.loading;
    }
    stage(blob, name) {
      this.active(); if (this.returning || this.failed) throw new Error('File return is already in progress.');
      if (!blob || !Number.isInteger(blob.size) || blob.size < 1 || blob.size > LIMITS.fileBytes ||
          this.reserved >= LIMITS.files || this.reservedBytes + blob.size > LIMITS.totalBytes) throw new Error('Generated files exceed chat limits.');
      const id = String(this.reserved++); this.reservedBytes += blob.size;
      this.notify('Preparing file to return…');
      const filename = safeName(name || 'document.pdf'); const mime = mimeFor(filename, blob.type);
      // Capture the Blob synchronously before upstream revokes its object URL.
      const retained = blob;
      const task = this.queue.then(async () => {
        this.active(); const data = new Uint8Array(await retained.arrayBuffer()); this.active();
        if (data.length !== retained.size) throw new Error('Generated file changed.');
        const hash = new Uint8Array(await this.crypto.subtle.digest('SHA-256',data)); this.active();
        const digest = Array.from(hash).map(x => x.toString(16).padStart(2,'0')).join('');
        const query = new URLSearchParams({ name:filename,mime,sha256:digest });
        await this.call(`outputs/${id}?${query}`, { method:'POST',headers:{'Content-Type':'application/octet-stream'},body:data });
        this.active(); this.outputs.push({ id,name:filename,bytes:data.length }); this.notify('File ready to return to chat.');
      });
      this.queue = task.catch(e => { if (!this.retired) { this.failed = true; this.notify('The file could not be returned. Close tools and try again.'); } throw e; });
      // Event handlers can attach their own catch; this prevents an unhandled queue rejection.
      this.queue.catch(() => {}); return task;
    }
    async finish() {
      this.active(); if (this.returning) return; this.returning = true; this.notify('Returning files to chat…');
      await this.load(); await this.queue; this.active();
      if (this.failed || !this.outputs.length) { this.returning = false; throw new Error('No generated file is ready.'); }
      await this.json('complete', { outputs:this.outputs.map(x => x.id) }); this.active();
      this.completed = true; this.retired = true; this.files = []; this.notify('Files returned.'); this.navigate(this.plan.returnUrl);
    }
    async closeWithoutExport() {
      this.active();
      if (this.returning || this.reserved !== 0 || this.failed) throw new Error('Generated files must be returned or cancelled.');
      this.returning = true; this.notify('Closing tools without exporting…');
      await this.load(); this.active();
      if (this.reserved !== 0) throw new Error('An export is already in progress.');
      await this.json('complete', { outputs:[],closedWithoutExport:true }); this.active();
      this.completed = true; this.retired = true; this.files = []; this.notify('Tools closed without exporting.'); this.navigate(this.plan.returnUrl);
    }
    async cancel() {
      if (this.retired) return;
      this.retired = true; this.abort.abort(); this.files = []; this.notify('Document tools closed.');
      try {
        await this.json('fail',{cancelled:true,message:'The document task was cancelled.'},true);
      } catch (_) { /* Native cancellation/teardown remains authoritative. */ }
    }
  }
  function viewerAllowed(config, href, origin) {
    const url = new URL(href); if (url.origin !== origin || VIEWERS[config.route] !== url.pathname) return false;
    const keys = Array.from(url.searchParams.keys()); if (keys.length !== 1 || keys[0] !== 'file') return false;
    try { const file = new URL(url.searchParams.get('file')); return file.protocol === 'blob:' && file.origin === origin; }
    catch (_) { return false; }
  }
  function theme(win, config) {
    const html = win.document.documentElement; html.setAttribute('data-ripple-inline-document','');
    html.setAttribute('data-ripple-document-route',config.route);
    if (win !== win.top) html.setAttribute('data-ripple-document-viewer',
      win.location.pathname === '/pdfjs-viewer/viewer.html' ? 'modern' : 'annotation');
    html.classList.toggle('dark',config.theme.dark); html.style.colorScheme = config.theme.dark ? 'dark' : 'light';
    for (const [key,value] of Object.entries(config.theme)) if (key !== 'dark') html.style.setProperty(`--ripple-${key}`,value);
    if (!win.document.querySelector('link[data-ripple-visual-style],link[href="/ripple-chat-visual.css"]')) {
      const link = win.document.createElement('link'); link.rel = 'stylesheet'; link.href = '/ripple-chat-visual.css';
      link.setAttribute('data-ripple-visual-style',''); win.document.head.append(link);
    }
  }
  // PDF.js commits/removes its active editor on every preset-scale resize, even
  // when the numeric scale is unchanged. An IME height change must not remove
  // the newly focused empty FreeText field. Keep width changes and user zooms.
  function deferFreeTextHeightResize(realm, active) {
    const document = realm.document;
    let width = realm.innerWidth, height = realm.innerHeight, pending = false, retired = false, replay = null;
    const editing = () => {
      const field = document.activeElement;
      return field && field.isConnected && field.matches('.freeTextEditor .internal[contenteditable="true"]');
    };
    const current = () => {
      if (retired || realm.document !== document) return false;
      try { active(); return true; } catch (_) { clear(); return false; }
    };
    const resize = event => {
      if (!current()) return;
      const nextWidth = realm.innerWidth, nextHeight = realm.innerHeight;
      const heightOnly = Number.isFinite(nextWidth) && Number.isFinite(nextHeight) &&
        nextWidth > 0 && nextHeight > 0 && Math.abs(nextWidth - width) < .5 &&
        (Math.abs(nextHeight - height) >= .5 || pending);
      width = nextWidth; height = nextHeight;
      const viewer = realm.PDFViewerApplication && realm.PDFViewerApplication.pdfViewer;
      if (heightOnly && editing() && viewer && ['auto','page-fit','page-width'].includes(viewer.currentScaleValue)) {
        pending = true; event.stopImmediatePropagation();
        // Native/CSS geometry and PDF.js's ResizeObserver still resize normally.
        // Update visible rendering without the preset re-assignment that commits.
        viewer.update(); return;
      }
      pending = false;
    };
    const focusout = () => {
      if (!pending || replay !== null) return;
      // A native focus event can run microtasks between its capture and bubble
      // listeners. Let PDF.js synchronously commit and measure the still-visible
      // editor before a preset resize can hide/rebuild its annotation layer.
      replay = realm.setTimeout(() => {
        replay = null;
        if (!current() || !pending || editing()) return;
        pending = false; realm.dispatchEvent(new realm.Event('resize'));
      },0);
    };
    const clear = () => {
      if (retired) return; retired = true; pending = false;
      if (replay !== null) { realm.clearTimeout(replay); replay = null; }
      realm.removeEventListener('resize',resize,true); document.removeEventListener('focusout',focusout,true);
      realm.removeEventListener('pagehide',clear);
    };
    realm.addEventListener('resize',resize,true); document.addEventListener('focusout',focusout,true);
    realm.addEventListener('pagehide',clear,{once:true});
    return clear;
  }
  function install(win) {
    const element = win.document.getElementById('ripple-inline-document-config');
    if (!element || element.tagName !== 'SCRIPT' || element.type !== 'application/json') throw new Error('Missing visual task.');
    const config = validateConfig(JSON.parse(element.textContent)); const origin = localOrigin(win.location.origin);
    const top = win.top;
    if (top !== win) {
      if (!viewerAllowed(config,win.location.href,origin) || !top.__rippleInlineDocument) throw new Error('Invalid viewer owner.');
      top.__rippleInlineDocument.installRealm(win,config); return null;
    }
    const u = new URL(win.location.href);
    if (u.pathname !== `/${config.route}.html` || Array.from(u.searchParams.keys()).length !== 1 ||
        u.searchParams.getAll('job').length !== 1 || u.searchParams.get('job') !== config.job) throw new Error('Invalid tool owner.');
    let ui = null;
    const controller = new Controller(config,origin,{request:win.fetch.bind(win),crypto:win.crypto,File:win.File,
      navigate:href => win.location.assign(href),changed:state => { if (ui) ui(state); }});
    const realms = new WeakMap(); const cleanups = new Set(); const allUrls = new Map();let closeChooser = null;
    function status(message) { controller.notify(message); }
    const externalImageEditNote = 'External image editing with automatic re-import is unavailable in chat. Use Replace image to choose an attached image.';
    async function choose(input, realm, options = {}) {
      const ownedDocument = realm.document;
      const active = () => {controller.active();if (realms.get(realm) !== ownedDocument || realm.document !== ownedDocument) throw CANCELLED();};
      await controller.load(); active();
      const accepted = controller.files.filter(f => accepts(f,input ? input.accept : (options.accept || '')));
      if (!accepted.length) { status('Attach a matching file in chat, then reopen this tool.'); throw CANCELLED(); }
      return new Promise((resolve,reject) => {
        if (closeChooser) closeChooser(null);
        const chooser = win.document.createElement('section'); chooser.setAttribute('data-ripple-file-chooser','');chooser.setAttribute('role','group');chooser.setAttribute('aria-labelledby','ripple-file-choice-title');chooser.tabIndex=-1;
        const title = win.document.createElement('h2');title.id='ripple-file-choice-title'; title.textContent = 'Choose from this chat’s attached files'; chooser.append(title);
        const multiple = input ? input.multiple : !!options.multiple; const choices = [];
        for (const file of accepted) {
          const label = win.document.createElement('label'), check = win.document.createElement('input');
          check.type = multiple ? 'checkbox' : 'radio'; check.name = 'ripple-attached-file'; choices.push([check,file]);
          label.append(check,win.document.createTextNode(file.name)); chooser.append(label);
        }
        let settled = false;
        const close = (files) => { if (settled) return; settled = true;chooser.remove();if (closeChooser === close) closeChooser=null;controller.abort.signal.removeEventListener('abort',aborted);realm.removeEventListener('pagehide',aborted);
          if (files) resolve(files); else reject(CANCELLED()); };
        closeChooser=close;
        const aborted = () => close(null); controller.abort.signal.addEventListener('abort',aborted,{once:true});realm.addEventListener('pagehide',aborted,{once:true});
        const use = win.document.createElement('button'); use.type='button'; use.textContent='Use selected files';
        use.onclick = () => { try {active();const files = choices.filter(x => x[0].checked).map(x => x[1]);if (files.length) close(files);} catch (_) {close(null);} };
        const cancel = win.document.createElement('button'); cancel.type='button'; cancel.textContent='Cancel'; cancel.onclick=() => close(null);
        chooser.append(use,cancel);win.document.body.prepend(chooser);
        chooser.focus({preventScroll:true});if (typeof chooser.scrollIntoView === 'function') chooser.scrollIntoView({block:'start'});
      });
    }
    function assign(input, realm, files) {
      controller.active();
      if (realms.get(realm) !== realm.document || input.ownerDocument !== realm.document || !input.isConnected) throw CANCELLED();
      const transfer = new realm.DataTransfer();
      for (const file of files) transfer.items.add(file); input.files = transfer.files;
      input.dispatchEvent(new realm.Event('input',{bubbles:true})); input.dispatchEvent(new realm.Event('change',{bubbles:true}));
    }
    function installRealm(realm, childConfig) {
      controller.active();
      if (childConfig.job !== config.job || childConfig.route !== config.route || childConfig.title !== config.title ||
          realm.location.origin !== origin || (realm !== win && !viewerAllowed(config,realm.location.href,origin))) throw new Error('Invalid child tools.');
      if (realms.get(realm) === realm.document) return; realms.set(realm,realm.document); theme(realm,config);
      const ownedDocument = realm.document; let realmRetired = false;
      const active = () => {controller.active();if (realmRetired || realm.document !== ownedDocument) throw CANCELLED();};
      const clearFreeTextResize = config.route === 'sign-pdf' && realm !== win &&
        realm.location.pathname === '/pdfjs-viewer/viewer.html' ? deferFreeTextHeightResize(realm,active) : () => {};
      const urls = new Map(); const originalCreate = realm.URL.createObjectURL.bind(realm.URL), originalRevoke = realm.URL.revokeObjectURL.bind(realm.URL);
      const unregister = key => {const entry=allUrls.get(key);if (entry) entry.urls.delete(key);allUrls.delete(key);urls.delete(key);};
      realm.URL.createObjectURL = function(blob) {active();const url = originalCreate(blob);
        // Cap metadata across all owned realms. An evicted preview still belongs
        // to its browser document and is released by its revoke/document teardown.
        if (allUrls.size >= 1024) unregister(allUrls.keys().next().value);
        // Weak references do not retain every preview/thumbnail indefinitely. Same-turn
        // create→click→revoke is guaranteed to retain the object until capture takes it.
        const ref = typeof WeakRef === 'function' ? new WeakRef(blob) : {deref:() => blob};
        urls.set(url,ref); allUrls.set(url,{ref,urls}); return url; };
      realm.URL.revokeObjectURL = function(url) {unregister(String(url).split('#')[0]);return originalRevoke(url);};
      function capture(anchor) {
        active(); if (anchor.ownerDocument !== ownedDocument) throw CANCELLED();
        const href = anchor.href; const url = new URL(href,realm.location.href);
        if (!anchor.hasAttribute('download')) return false;
        if (url.protocol !== 'blob:' || url.origin !== origin) throw new Error('Only generated local files can return to chat.');
        const entry = allUrls.get(url.href.split('#')[0]); const blob = entry && entry.ref.deref();
        if (!blob) throw new Error('The generated file is unavailable. Generate it again.');
        controller.stage(blob,anchor.download || 'document.pdf').catch(() => {}); return true;
      }
      const originalAnchorClick = realm.HTMLAnchorElement.prototype.click;
      realm.HTMLAnchorElement.prototype.click = function() { try { if (capture(this)) return; }
        catch (_) { status('The file could not be returned. Generate it again or close tools.'); return; }
        const url = new URL(this.href,realm.location.href); if (url.origin === origin && url.pathname === realm.location.pathname && url.search === realm.location.search && url.hash) return originalAnchorClick.call(this);
        status('Links outside this document tool are unavailable.'); };
      const originalInputClick = realm.HTMLInputElement.prototype.click;
      const originalShowPicker = realm.HTMLInputElement.prototype.showPicker;
      realm.HTMLInputElement.prototype.click = function() { if (this.type !== 'file') return originalInputClick.call(this);
        try {active();choose(this,realm).then(files => assign(this,realm,files)).catch(() => {});} catch (_) {} };
      realm.HTMLInputElement.prototype.showPicker = function() { if (this.type === 'file') this.click();
        else if (originalShowPicker) originalShowPicker.call(this); else originalInputClick.call(this); };
      const click = e => {
        // This one editcore control needs a live external file handle and polling.
        // Returning a generated file to chat cannot implement that watcher.
        if (config.route === 'edit-pdf-text' && realm === win && e.target &&
            e.target.closest && e.target.closest('#extEdit')) {
          e.preventDefault();e.stopImmediatePropagation();status(externalImageEditNote);return;
        }
        const input = e.target && e.target.closest && e.target.closest('input[type="file"]');
        if (input) { e.preventDefault(); e.stopImmediatePropagation(); choose(input,realm).then(files => assign(input,realm,files)).catch(() => {}); return; }
        const anchor = e.target && e.target.closest && e.target.closest('a[href]');
        if (anchor) { const url = new URL(anchor.href,realm.location.href);
          if (anchor.hasAttribute('download') || url.origin !== origin || url.pathname !== realm.location.pathname || url.search !== realm.location.search) {
            e.preventDefault(); e.stopImmediatePropagation(); try { if (!capture(anchor)) status('Links outside this document tool are unavailable.'); }
            catch (_) { status('The file could not be returned. Generate it again or close tools.'); }
          }
        }
      };
      realm.document.addEventListener('click',click,true);
      const drop = e => { if (e.dataTransfer && e.dataTransfer.files && e.dataTransfer.files.length) {
        e.preventDefault(); e.stopImmediatePropagation(); status('Use the attached-file chooser; add other files in chat.'); } };
      realm.document.addEventListener('drop',drop,true);
      const denyWindow = function() { throw new realm.DOMException('New document windows are unavailable.','NotAllowedError'); };
      // The existing offline guard assigns window.open after this early adapter.
      // Accept that assignment without weakening this owned visual-page policy
      // or throwing out the guard's remaining request/input checks.
      Object.defineProperty(realm,'open',{get:() => denyWindow,set:() => {},configurable:false});
      realm.showOpenFilePicker = async options => {
        active();
        const accept = Object.values((options && options.types) || []).flatMap(t => Object.entries(t.accept || {}).flatMap(([mime,ext]) => [mime,...ext])).join(',');
        const files = await choose(null,realm,{multiple:options && options.multiple,accept});
        return files.map(file => ({kind:'file',name:file.name,getFile:async () => {active();return file;}}));
      };
      realm.showDirectoryPicker = async () => { throw new realm.DOMException('Return generated files to chat instead.','NotAllowedError'); };
      realm.showSaveFilePicker = async options => {
        active(); const name = safeName(options && options.suggestedName || 'document.pdf');
        return { kind:'file',name,createWritable:async () => {
          let data = new Uint8Array(0), position = 0, closed = false;
          const check = () => {active();if (closed) throw new Error('File writer closed.');};
          return {
            write:async value => { check(); let chunk = value;
              if (object(value) && value.type === 'seek') { if (!Number.isInteger(value.position) || value.position < 0 || value.position > LIMITS.fileBytes) throw new Error('Invalid file position.');position=value.position;return; }
              if (object(value) && value.type === 'truncate') { if (!Number.isInteger(value.size) || value.size < 0 || value.size > LIMITS.fileBytes) throw new Error('Invalid file size.');const next=new Uint8Array(value.size);next.set(data.subarray(0,value.size));data=next;position=Math.min(position,value.size);return; }
              if (object(value) && value.type === 'write') { if (value.position !== undefined) {if (!Number.isInteger(value.position) || value.position < 0) throw new Error('Invalid file position.');position=value.position;}chunk=value.data; }
              const blob = new realm.Blob([chunk]); if (position + blob.size > LIMITS.fileBytes) throw new Error('Generated file too large.');
              const bytes = new Uint8Array(await blob.arrayBuffer());check();const next=new Uint8Array(Math.max(data.length,position+bytes.length));next.set(data);next.set(bytes,position);data=next;position+=bytes.length;
            },
            close:async () => {check();closed=true;await controller.stage(new realm.Blob([data],{type:mimeFor(name,'')}),name);data=new Uint8Array(0);},
            abort:async () => {closed=true;data=new Uint8Array(0);}
          };
        }};
      };
      const clear = () => {
        if (realmRetired) return;realmRetired=true;clearFreeTextResize();
        if (realms.get(realm) === ownedDocument) realms.delete(realm);
        for (const url of urls.keys()) {originalRevoke(url);allUrls.delete(url);}urls.clear();
        ownedDocument.removeEventListener('click',click,true);ownedDocument.removeEventListener('drop',drop,true);
        realm.removeEventListener('pagehide',clear);cleanups.delete(clear);
      };
      cleanups.add(clear);if (realm !== win) realm.addEventListener('pagehide',clear,{once:true});
    }
    Object.defineProperty(win,'__rippleInlineDocument',{value:Object.freeze({installRealm}),configurable:false});
    installRealm(win,config);
    const ready = async () => {
      if (config.route === 'edit-pdf-text' && win.document.getElementById('extEdit')) {
        const note = win.document.createElement('p');note.id='ripple-external-image-edit-note';
        note.textContent=externalImageEditNote;win.document.body.prepend(note);
      }
      const bar = win.document.createElement('section');bar.id='ripple-visual-return';bar.setAttribute('aria-label','Return document files to chat');
      const message = win.document.createElement('p');message.setAttribute('role','status');
      const list = win.document.createElement('ul');const done = win.document.createElement('button');done.type='button';done.textContent='Return files to chat';
      const close = win.document.createElement('button');close.type='button';close.textContent='Close without export';
      const cancel = win.document.createElement('button');cancel.type='button';cancel.textContent='Cancel task';
      bar.append(message,list,done,close,cancel);win.document.body.append(bar);
      ui = state => {message.textContent=state.message;list.replaceChildren();for (const out of state.outputs) {const item=win.document.createElement('li');item.textContent=out.name;list.append(item);}done.disabled=!state.outputs.length || state.busy;close.disabled=!state.canCloseWithoutExport;};
      done.onclick=() => controller.finish().catch(() => status('Files could not be returned. Close tools and try again.'));
      close.onclick=() => controller.closeWithoutExport().catch(() => status('Tools could not close cleanly. Cancel the task and try again.'));
      cancel.onclick=() => controller.cancel();status('Loading attached files…');
      try {
        await controller.load();controller.active();
        // No synthetic auto-change: route modules may still be initializing.
        // An explicit chooser click supplies only already attached matching files.
      } catch (_) {if (!controller.retired) status('Attached files are unavailable. Close tools and try again.');}
    };
    if (win.document.readyState==='loading') win.document.addEventListener('DOMContentLoaded',ready,{once:true});else ready();
    win.addEventListener('pagehide',() => {if (!controller.completed) controller.cancel();for (const clear of cleanups) {try {clear();} catch (_) {}}},{once:true});
    return controller;
  }
  return Object.freeze({ROUTES,VIEWERS,LIMITS,validateConfig,validatePlan,localOrigin,readBounded,accepts,safeName,mimeFor,Controller,viewerAllowed,install});
});
