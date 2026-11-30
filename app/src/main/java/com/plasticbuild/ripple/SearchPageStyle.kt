package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Color
import org.json.JSONObject
import java.net.URI
import java.util.Locale

/** Presentation only: never extracts results, replaces controls, or accesses challenge frames. */
internal object SearchPageStyle {
    private val googleHosts = setOf("google.com", "www.google.com", "lens.google.com")
    private val tineyeHosts = setOf("tineye.com", "www.tineye.com")
    private val bingHosts = setOf("bing.com", "www.bing.com", "cn.bing.com")
    private fun uri(url: String?): URI? = try { URI(url ?: "") } catch (_: Exception) { null }
    private fun trustedHost(url: String?): String? {
        val uri = uri(url) ?: return null
        if (uri.scheme != "https" || uri.userInfo != null || uri.port !in listOf(-1, 443)) return null
        return uri.host?.lowercase(Locale.ROOT)
    }
    fun provider(url: String?): String? = when (trustedHost(url)) {
        in googleHosts -> "google"
        in tineyeHosts -> "tineye"
        in bingHosts -> "bing"
        else -> null
    }
    fun isChallenge(url: String?): Boolean {
        val path = uri(url)?.path.orEmpty().lowercase(Locale.ROOT)
        return path.split('/').any { it == "sorry" || it.contains("captcha") || it == "challenge" || it == "checkpoint" }
    }
    fun canStyle(url: String?) = provider(url) in setOf("google", "bing") && !isChallenge(url) &&
        !uri(url)?.path.orEmpty().lowercase(Locale.ROOT).split('/').any { it in setOf("login", "signin", "account", "accounts", "auth", "passport", "register", "consent") }

    fun script(context: Context, url: String?, enabled: Boolean): String {
        val theme = if (canStyle(url)) provider(url) else null
        val css = (if (theme == null || !enabled) "" else css(context, theme)) +
            (if (theme == "google") googleSignInCss else "")
        // Recheck location in JavaScript too: evaluateJavascript can run after a navigation.
        val expectedHost = JSONObject.quote(if (theme != null) trustedHost(url) else "")
        val paintPanels = enabled && theme in setOf("google", "bing")
        val patterns = if (theme != null) SourcePatternUpdater.manifest(context) else SourcePatternManifest(0, emptyList())
        val patternRules = org.json.JSONArray().also { array -> patterns.rules.filter { it.provider == theme }.forEach {
            array.put(JSONObject().put("selector", it.selector).put("kind", it.kind))
        } }
        return """
            (() => {
              const id = 'circle-search-glass';
              const markers = ['data-circle-glass-panel','data-circle-glass-ink','data-circle-glass-fade','data-circle-glass-before','data-circle-glass-after','data-circle-google-brand','data-circle-google-feedback','data-circle-google-menu','data-circle-google-composer','data-circle-google-editor','data-circle-google-composer-layer','data-circle-google-hint','data-circle-google-dock','data-circle-google-control','data-circle-bing-brand','data-circle-bing-menu','data-circle-bing-control','data-circle-source-pattern'];
              const markerSelector=markers.map(key=>'['+key+']').join(',');
              const clearMarkers=node=>markers.forEach(key=>node.removeAttribute(key));
              const challenge = 'iframe[src*="recaptcha"],iframe[src*="hcaptcha"],iframe[src*="challenges.cloudflare.com"],.g-recaptcha,.h-captcha,#captcha-form';
              const css = ${JSONObject.quote(css)};
              const google=${theme == "google"};
              const bing=${theme == "bing"};
              const sourcePatterns=$patternRules;
              const sourcePatternVersion=${JSONObject.quote(patterns.version.toString())};
              const path=(()=>{try{return decodeURIComponent(location.pathname)}catch(_){return location.pathname}})();
              const allowed=location.protocol==='https:'&&location.hostname===$expectedHost&&!/\/(sorry|[^/]*captcha[^/]*|challenge|checkpoint|login|signin|accounts?|auth|passport|register|consent)(\/|${'$'})/i.test(path)&&!document.querySelector(challenge)&&!document.getElementById('yvlrue')&&css&&document.head;
              const old=document.getElementById(id);
              // Returning to a retained page must not briefly remove its existing theme.
              if(allowed&&old&&old.textContent===css&&window.__circleGlassObserver&&typeof window.__circleGlassCleanup==='function'&&window.__circleSourcePatternVersion===sourcePatternVersion)return;
              if (typeof window.__circleGlassCleanup === 'function') window.__circleGlassCleanup();
              if (window.__circleGlassObserver) { window.__circleGlassObserver.disconnect(); window.__circleGlassObserver = null; }
              if (old) old.remove();
              document.querySelectorAll(markerSelector).forEach(clearMarkers);
              if (!allowed) return;
              const style = document.createElement('style'); style.id = id; style.textContent = css;
              document.head.appendChild(style);
              let stopped = false, frame = 0;
              const queue = [], queued = new WeakSet(), dirty = new WeakSet();
              const sourceMarked = new Map(); // At most 64 downloaded matches; no unbounded mutation scan.
              const panelTags = new Set(['HTML','BODY','MAIN','SECTION','ARTICLE','HEADER','NAV','FOOTER','FORM','DIV','C-WIZ']);
              const textTags = new Set(['P','SPAN','DIV','H1','H2','H3','H4','H5','H6','LI','LABEL','SMALL','STRONG','EM','A']);
              function glassControl(node) {
                if(!node||!node.matches('button,[role="button"],a'))return false;
                const label=(node.getAttribute('aria-label')||node.textContent).replace(/\s+/g,' ').trim();
                return /^(?:show (?:more|less)|see more|add to your search)$/i.test(label)||(bing&&/^read (?:all|more)$/i.test(label));
              }
              function neutralFade(value) {
                if (!value || !/(?:linear|radial)-gradient\(/i.test(value) || /url\(|image-set\(/i.test(value)) return false;
                // Chromium may retain CSS Color 4 notation in computed gradients.
                value=value.replace(/color\(srgb\s+([\d.]+)\s+([\d.]+)\s+([\d.]+)(?:\s*\/\s*([\d.]+))?\)/gi,(_,r,g,b,a)=>'rgba('+[+r*255,+g*255,+b*255,a===undefined?1:+a].join(',')+')');
                value=value.replace(/\bin\s+(?:srgb|srgb-linear|oklab|oklch|lab|lch)\b/gi,'');
                const colors=value.match(/rgba?\([^)]*\)/gi);if(!colors||colors.length<2)return false;
                let visible=false;
                for(const color of colors){const c=color.match(/[\d.]+/g).map(Number);if(c.length<3)return false;const a=c.length>3?c[3]:1;if(a<=.05)continue;visible=true;const low=Math.min(...c.slice(0,3)),high=Math.max(...c.slice(0,3));if(!(high-low<=18&&low>=220)&&!(bing&&low>=195&&high-low<=65&&c[2]>=c[0]-8&&c[1]>=c[0]-8))return false;}
                const rest=value.replace(/rgba?\([^)]*\)/gi,'').replace(/(?:repeating-)?(?:linear|radial)-gradient\(/gi,'').replace(/(?:deg|grad|rad|turn|px|rem|em|vh|vw)\b/gi,'').replace(/\b(?:to|top|bottom|left|right|circle|ellipse|at|closest-side|closest-corner|farthest-side|farthest-corner)\b/gi,'');
                return visible && /^[\d\s.,%()+-]*$/.test(rest);
              }
              function menuGlyph(node) {
                // Google's AI header can use an unlabeled hamburger + sparkle SVG.
                // Recognize three flat, aligned bars; do not hide arbitrary left-side icons.
                const svg=node.tagName.toLowerCase()==='svg'?node:node.querySelector('svg');if(!svg)return false;
                const box=(svg.getAttribute('viewBox')||'').trim().split(/[\s,]+/).map(Number);
                const scale=box.length===4&&box[2]>0?24/box[2]:1;
                const bars=[];
                for(const path of Array.from(svg.querySelectorAll('path')).slice(0,8)){
                  const d=path.getAttribute('d')||'';if(d.length>2048)continue;
                  for(const part of d.match(/M[^Mm]*/g)||[]){
                    if(/[^MLHVZlhvz\d\s.,+eE-]/.test(part))continue;
                    const tokens=part.match(/[MLHVZlhvz]|[-+]?(?:\d*\.\d+|\d+\.?\d*)(?:[eE][-+]?\d+)?/g)||[];
                    let x=0,y=0,command='',index=0,valid=true;const points=[];
                    while(index<tokens.length){
                      if(/^[a-z]$/i.test(tokens[index]))command=tokens[index++];
                      if(command==='Z'||command==='z')break;
                      if(command==='M'||command==='L'||command==='l'){
                        if(index+1>=tokens.length||isNaN(+tokens[index])||isNaN(+tokens[index+1])){valid=false;break;}
                        const a=+tokens[index++],b=+tokens[index++];x=command==='l'?x+a:a;y=command==='l'?y+b:b;if(command==='M')command='L';
                      }else if(command==='H'||command==='h'||command==='V'||command==='v'){
                        if(index>=tokens.length||isNaN(+tokens[index])){valid=false;break;}
                        const a=+tokens[index++];if(command==='H')x=a;else if(command==='h')x+=a;else if(command==='V')y=a;else y+=a;
                      }else{valid=false;break;}
                      points.push([x,y]);
                    }
                    if(!valid||points.length<3)continue;
                    const xs=points.map(p=>p[0]*scale),ys=points.map(p=>p[1]*scale),left=Math.min(...xs),top=Math.min(...ys),width=Math.max(...xs)-left,height=Math.max(...ys)-top;
                    if(width>=4&&width<=48&&height>0&&height<=3.5&&width>=height*3)bars.push({left,top,height});
                  }
                }
                if(bars.length!==3)return false;bars.sort((a,b)=>a.top-b.top);
                return Math.max(...bars.map(b=>b.left))-Math.min(...bars.map(b=>b.left))<=3&&bars[1].top-bars[0].top>=3&&bars[2].top-bars[1].top>=3&&bars[2].top-bars[0].top<=24;
              }
              function sourceMenuGlyph(node) {
                if(menuGlyph(node))return true;
                const svg=node.querySelector('svg');if(!svg)return false;
                const rects=Array.from(svg.querySelectorAll('rect')).slice(0,4);if(rects.length!==3)return false;
                const view=(svg.getAttribute('viewBox')||'0 0 24 24').trim().split(/[\s,]+/).map(Number),scale=view.length===4&&view[2]>0?24/view[2]:1;
                const bars=rects.map(rect=>({left:+rect.getAttribute('x')*scale,top:+rect.getAttribute('y')*scale,width:+rect.getAttribute('width')*scale,height:+rect.getAttribute('height')*scale})).sort((a,b)=>a.top-b.top);
                return bars.every(bar=>bar.width>=4&&bar.width<=48&&bar.height>0&&bar.height<=3.5&&bar.width>=bar.height*3)&&Math.max(...bars.map(bar=>bar.left))-Math.min(...bars.map(bar=>bar.left))<=3&&bars[1].top-bars[0].top>=3&&bars[2].top-bars[1].top>=3&&bars[2].top-bars[0].top<=24;
              }
              function sourcePatternMarker(node) {
                if(!sourcePatterns.length)return null;
                // A selector matches only this element. Never promote it to an ancestor.
                const protectedScope='iframe,form,[role="search"],input,textarea,select,[contenteditable]:not([contenteditable="false"]),[role="textbox"],[role="tab"],[role="tablist"],#hdtb,#topnav,#top_nav,#b_scopebar,.b_scopebar,#rso,#b_results,article,.iusc,.imgpt,[data-circle-search-result],[role="dialog"],dialog,#captcha-form,[data-circle-google-composer],[data-circle-google-editor]';
                if(node.closest(protectedScope)||node.querySelector(protectedScope)||node.matches('html,body,main,section,article,header,nav,footer'))return null;
                if(!node.closest('#gb,#searchform,#search-form,#b_header,.b_header,#detailHeader,#detailheader,header,[role="banner"]'))return null;
                const rect=node.getBoundingClientRect(),top=rect.top+scrollY;
                if(top<0||top>180||rect.left<0||rect.width<=0||rect.width>280||rect.height<=0||rect.height>110)return null;
                const rule=sourcePatterns.find(rule=>node.matches(rule.selector));if(!rule)return null;
                const label=(node.getAttribute('aria-label')||node.getAttribute('title')||node.getAttribute('alt')||node.textContent).replace(/\s+/g,' ').trim();
                if(rule.kind==='menu'){
                  if(!node.matches('button,a,[role="button"]')||rect.width>80||rect.height>80)return null;
                  if(node.querySelector('a,button,[role="button"],[role="link"]'))return null;
                  if(google?rect.left>=100:rect.left<=innerWidth*.55)return null;
                  if(!/^(?:menu|open menu|main menu|navigation drawer|sidebar|settings(?: and more)?|more options)$/i.test(label)&&!sourceMenuGlyph(node))return null;
                  return google?'data-circle-google-menu':'data-circle-bing-menu';
                }
                if(rule.kind==='logo'&&rect.left<120&&node.matches('a,img,svg,[role="img"],div,span')&&
                    (node.matches('img,svg,[role="img"]')||node.querySelector('img,svg,[role="img"]'))){
                  if(node.closest('button,[role="button"]')||node.querySelector('a,button,[role="button"],[role="link"]'))return null;
                  const roleLink=node.closest('[role="link"]');if(roleLink&&roleLink.tagName!=='A')return null;
                  const visual=node.matches('img,svg,[role="img"]')?node:node.querySelector('img,svg,[role="img"]');
                  const identity=node.getAttribute('aria-label')||node.getAttribute('title')||node.getAttribute('alt')||visual?.getAttribute('aria-label')||visual?.getAttribute('alt')||'';
                  if(!(google?/^google(?: logo| home)?$/i:/^(?:microsoft(?: bing)?|bing)(?: logo| home)?$/i).test(identity.trim()))return null;
                  const link=node.closest('a');if(link)try{
                    const target=new URL(link.href,location.href),hosts=google?['google.com','www.google.com']:['bing.com','www.bing.com','cn.bing.com'];
                    if(!hosts.includes(target.hostname)||target.protocol!=='https:'||!['/','/webhp'].includes(target.pathname)||target.searchParams.has('q'))return null;
                  }catch(_){return null;}
                  return google?'data-circle-google-brand':'data-circle-bing-brand';
                }
                return null;
              }
              function chromeMarker(node) {
                if(node.closest('[role="dialog"],dialog,#captcha-form'))return null;
                const label=(node.getAttribute('aria-label')||node.getAttribute('title')||'').trim();
                if((node.tagName==='BUTTON'||node.getAttribute('role')==='button')&&/^(?:send )?feedback$/i.test(label||node.textContent.trim()))return 'data-circle-google-feedback';
                if(node.tagName==='A'){
                  try{const u=new URL(node.href,location.href);if(u.hostname==='www.google.com'&&u.pathname.startsWith('/tools/feedback'))return 'data-circle-google-feedback';}catch(_){}
                }
                const rect=node.getBoundingClientRect();if(rect.top+scrollY>180||rect.width>280||rect.height>110)return null;
                // AI Mode's header can live inside #search; preserve actual result-card menus.
                const result=node.closest('#rso,article,[data-circle-search-result]');
                const protectedControl=node.closest('[role="tablist"],[role="tab"],#hdtb,#topnav,#top_nav,form,[role="search"],[data-circle-google-composer]');
                const owner=node.closest('button,a,[role="button"]');
                const menuLabel=label||owner?.getAttribute('aria-label')||owner?.getAttribute('title')||node.querySelector('svg title')?.textContent||node.textContent.replace(/\s+/g,' ').trim();
                if(!result&&!protectedControl&&rect.left>=0&&rect.left<100&&rect.width>0&&rect.width<=80&&rect.height>0&&rect.height<=80){
                  const clickable=node.matches('button,a,[role="button"]');
                  const menuNamed=/\b(?:menu|navigation drawer|sidebar)\b|^menu(?:_open)?(?:_spark)?$/i.test(menuLabel);
                  if((clickable&&menuNamed)||((!menuLabel.trim()||menuNamed)&&(clickable||node.tagName.toLowerCase()==='svg')&&menuGlyph(node)))return 'data-circle-google-menu';
                  if(node.tagName==='A')try{const u=new URL(node.href,location.href);if(['google.com','www.google.com'].includes(u.hostname)&&u.pathname==='/search'&&u.searchParams.get('udm')==='50'&&!u.searchParams.has('q')&&!u.searchParams.has('vsrid')&&node.querySelector('svg,img'))return 'data-circle-google-brand';}catch(_){}
                }
                if(node.closest('#rso,#search,[data-circle-search-result]'))return null;
                if(node.tagName==='A'){
                  try{const u=new URL(node.href,location.href);if(['google.com','www.google.com'].includes(u.hostname)&&['/','/webhp'].includes(u.pathname)&&!u.searchParams.has('q')&&(node.querySelector('svg,img,[role="img"]')||/^google(?: home)?$/i.test(label)))return 'data-circle-google-brand';}catch(_){}
                }
                if((node.tagName==='IMG'&&/^google$/i.test(node.getAttribute('alt')||'')&&/\/images\/branding\//.test(node.getAttribute('src')||''))||((node.tagName==='svg'||node.getAttribute('role')==='img')&&/^google$/i.test(label)))return 'data-circle-google-brand';
                return null;
              }
              function bingChromeMarker(node) {
                if(node.closest('#b_results,article,.iusc,.imgpt,[data-circle-search-result],[role="tablist"],[role="tab"],#b_scopebar,.b_scopebar,[role="dialog"],dialog,iframe,#captcha-form'))return null;
                const rect=node.getBoundingClientRect();
                if(rect.top+scrollY>180||rect.width<=0||rect.width>280||rect.height<=0||rect.height>110)return null;
                const header=node.closest('#b_header,.b_header,#detailHeader,#detailheader,header,[role="banner"]');
                // Mobile image search can place its CSS hamburger inside the query form.
                const knownMenu=node.matches('#id_sc,#id_h,#hb_s');
                const label=(node.getAttribute('aria-label')||node.getAttribute('title')||node.getAttribute('alt')||'').trim();
                const name=label||node.textContent.replace(/\s+/g,' ').trim();
                const editor='input:not([type="hidden"]),textarea,select,[contenteditable]:not([contenteditable="false"])';
                const menuCandidate=!node.matches('form,[role="search"],'+editor)&&!node.querySelector(editor)&&(knownMenu||(node.matches('button,a,[role="button"]')&&(/^(?:menu|open menu|main menu|settings(?: and more)?|more options)$/i.test(name)||(!name&&menuGlyph(node)))));
                if(node.closest('form,[role="search"]')&&!(header&&menuCandidate))return null;
                const knownLogo=node.matches('#b_logo,.b_logo,.b_logoArea');
                if(rect.left>=0&&rect.left<120){
                  if(header&&knownLogo)return 'data-circle-bing-brand';
                  if(header&&node.matches('img,svg,[role="img"]')&&/^(?:microsoft(?: bing)?|bing)(?: logo| home)?$/i.test(label))return 'data-circle-bing-brand';
                  if(node.tagName==='A'&&(header||rect.width<=100)){
                    const logo=node.querySelector('img,svg,[role="img"]');
                    const name=label||logo?.getAttribute('aria-label')||logo?.getAttribute('alt')||'';
                    try{const u=new URL(node.href,location.href);if(['bing.com','www.bing.com','cn.bing.com','microsoft.com','www.microsoft.com'].includes(u.hostname)&&u.pathname==='/'&&!u.searchParams.has('q')&&logo&&/^(?:microsoft(?: bing)?|bing)(?: logo| home)?$/i.test(name))return 'data-circle-bing-brand';}catch(_){}
                  }
                }
                if((header||knownMenu)&&rect.left>innerWidth*.55&&rect.width<=80&&rect.height<=80&&menuCandidate)return 'data-circle-bing-menu';
                return null;
              }
              function neutral(value, surface) {
                if (!value || !value.startsWith('rgb')) return false;
                const c = value.match(/[\d.]+/g); if (!c || c.length < 3) return false;
                const r = +c[0], g = +c[1], b = +c[2], a = c.length > 3 ? +c[3] : 1;
                const low = Math.min(r,g,b), high = Math.max(r,g,b);
                return a >= .85 && ((high-low <= 18 && (!surface || low >= 230 || high <= 45))||(bing&&surface&&low>=195&&high-low<=65&&b>=r-8&&g>=r-8));
              }
              function composerBacking(style) {
                if(style.backgroundImage!=='none'&&!neutralFade(style.backgroundImage))return false;
                const c=style.backgroundColor.match(/[\d.]+/g);if(!c||c.length<3)return false;
                return (c.length>3&&+c[3]<=.05)||Math.max(...c.slice(0,3).map(Number))-Math.min(...c.slice(0,3).map(Number))<=18;
              }
              function inkTone(node) {
                for(let parent=node;parent&&parent!==document.documentElement;parent=parent.parentElement){
                  const style=getComputedStyle(parent);
                  if(style.backgroundImage!=='none'&&!neutralFade(style.backgroundImage))return null;
                  const values=style.backgroundColor.match(/[\d.]+/g);
                  if(!values||values.length<3||(values.length>3&&+values[3]<.85))continue;
                  const box=parent.getBoundingClientRect();
                  if((panelTags.has(parent.tagName)||textTags.has(parent.tagName)||glassControl(parent))&&neutral(style.backgroundColor,true)&&box.width>=120&&box.height>=16)continue;
                  const linear=values.slice(0,3).map(v=>{const c=+v/255;return c<=.04045?c/12.92:Math.pow((c+.055)/1.055,2.4)});
                  const light=.2126*linear[0]+.7152*linear[1]+.0722*linear[2];
                  return light>.179?'dark':'light';
                }
                return 'theme';
              }
              function enqueue(root) {
                if (!root || root.nodeType !== 1 || queued.has(root) || queue.length >= 128) return;
                queued.add(root); queue.push({root:root, walker:document.createTreeWalker(root, NodeFilter.SHOW_ELEMENT), current:root});
                if (!frame) frame = requestAnimationFrame(paint);
              }
              function composer(node,changes) {
                if(!node.matches('textarea,input[name="q"],input[type="search"],[contenteditable]:not([contenteditable="false"])[role="textbox"]')||node.matches(':disabled,[readonly]')||node.closest('[role="dialog"],dialog,#captcha-form'))return;
                let label=[node.getAttribute('name'),node.getAttribute('aria-label'),node.getAttribute('placeholder'),node.getAttribute('aria-placeholder'),node.getAttribute('data-placeholder')].filter(Boolean).join(' ');
                for(let owner=node.parentElement,depth=0;owner&&depth<3;owner=owner.parentElement,depth++)label+=' '+[owner.getAttribute('aria-label'),owner.getAttribute('aria-placeholder'),owner.getAttribute('data-placeholder')].filter(Boolean).join(' ');
                const identified=/(?:\bq\b|ask|search|anything|follow.up)/i.test(label)||node.getAttribute('role')==='textbox';
                let surface=null,best=0,parent=node.parentElement;
                for(let depth=0;parent&&depth<9;depth++,parent=parent.parentElement){
                  if(parent.matches('body,html,main,[role="main"],#rso,#search,[role="dialog"],dialog'))break;
                  const box=parent.getBoundingClientRect();
                  if(box.height>260||box.width>innerWidth+8)break;
                  // Skip inline/zero-height wrappers to find the collapsed or expanded pill.
                  if(box.height<28||box.width<160)continue;
                  const rounded=parseFloat(getComputedStyle(parent).borderTopLeftRadius)>=12;
                  const controls=parent.querySelectorAll('button,[role="button"]').length>=2;
                  const form=parent.matches('form,[role="search"]');
                  if(!identified&&!(rounded&&controls))continue;
                  const score=(rounded?4:0)+(controls?2:0)+(form?1:0);
                  if(score>best){surface=parent;best=score;}
                }
                if(!surface)return;
                changes.push([surface,'data-circle-google-composer']);
                changes.push([node,'data-circle-google-editor']);
                const layers=surface.querySelectorAll('div,span,form,[role="search"],textarea,input,[role="textbox"]');
                for(let index=0;index<layers.length&&index<120;index++){
                  const layer=layers[index];if(layer.closest('[role="dialog"],dialog,svg,picture,video'))continue;
                  const style=getComputedStyle(layer);
                  if(composerBacking(style))changes.push([layer,'data-circle-google-composer-layer']);
                  for(const [pseudo,marker] of [['::before','data-circle-glass-before'],['::after','data-circle-glass-after']]){
                    const backing=getComputedStyle(layer,pseudo);
                    if(neutralFade(backing.backgroundImage)||(backing.content!=='none'&&composerBacking(backing)))changes.push([layer,marker]);
                  }
                  if(layer.matches('[data-placeholder],[aria-placeholder]')&&!layer.matches('textarea,input,[role="textbox"]'))changes.push([layer,'data-circle-google-hint']);
                }
                // Remove only neutral backing layers immediately around the real editor.
                for(let dock=surface.parentElement,depth=0;dock&&depth<3;dock=dock.parentElement,depth++){
                  if(dock.matches('body,html,main,[role="main"],#rso,#search,[role="dialog"],dialog'))break;
                  const box=dock.getBoundingClientRect(),style=getComputedStyle(dock);
                  if(box.height>320||box.width<160)break;
                  if(composerBacking(style))changes.push([dock,'data-circle-google-dock']);
                }
              }
              function paint() {
                frame = 0; if (stopped) return;
                const changes = []; let budget = 120;
                while (queue.length && budget-- > 0) {
                  const task = queue[0], node = task.current;
                  task.current = task.walker.nextNode();
                  if (!task.current) { queued.delete(task.root); queue.shift(); }
                  if (!node || !node.isConnected) continue;
                  // Reclassify changed surfaces atomically inside this frame. Removing
                  // markers in the observer would expose original fills until repaint.
                  if(dirty.has(node)){clearMarkers(node);dirty.delete(node);}
                  let chrome=google?chromeMarker(node):bing?bingChromeMarker(node):null;
                  if(!chrome&&sourceMarked.size<64){chrome=sourcePatternMarker(node);if(chrome){sourceMarked.set(node,chrome);changes.push([node,'data-circle-source-pattern',chrome]);}}
                  if(chrome)changes.push([node,chrome]);
                  if($paintPanels&&google)composer(node,changes);
                  const control=node.closest('button,[role="button"]');
                  if (!$paintPanels || node.closest('iframe,svg,canvas,picture,video,img,input,textarea,select,option,[role="dialog"],[role="img"],dialog,[contenteditable="true"]') || (control&&!glassControl(control))) continue;
                  if(glassControl(node))changes.push([node,bing?'data-circle-bing-control':'data-circle-google-control']);
                  const panel = panelTags.has(node.tagName)||textTags.has(node.tagName)||glassControl(node), ink = textTags.has(node.tagName)||glassControl(node);
                  if (!panel && !ink) continue;
                  const computed = getComputedStyle(node);
                  if(panel){
                    const bounds=node.getBoundingClientRect();
                    if(bounds.width>=24&&bounds.height>=1){
                      if(neutralFade(computed.backgroundImage))changes.push([node,'data-circle-glass-fade']);
                      if(neutralFade(getComputedStyle(node,'::before').backgroundImage))changes.push([node,'data-circle-glass-before']);
                      if(neutralFade(getComputedStyle(node,'::after').backgroundImage))changes.push([node,'data-circle-glass-after']);
                    }
                  }
                  if (panel && (computed.backgroundImage === 'none'||neutralFade(computed.backgroundImage)) && neutral(computed.backgroundColor, true)) {
                    const bounds = node.getBoundingClientRect();
                    if (bounds.width >= 120 && bounds.height >= 16) changes.push([node,'data-circle-glass-panel']);
                  }
                  if (ink && neutral(computed.color, false)) {const tone=inkTone(node);if(tone)changes.push([node,'data-circle-glass-ink',tone]);}
                }
                changes.forEach(([node,attribute,value]) => node.setAttribute(attribute,value||''));
                if (queue.length) frame = requestAnimationFrame(paint);
              }
              const observer = new MutationObserver(records => {
                if (document.querySelector(challenge)) { cleanup(); return; }
                // Remove only downloaded markers before reclassification: display:none
                // must not trap old geometry or conceal a newly inserted protected editor.
                for(const [node,marker] of sourceMarked){node.removeAttribute(marker);node.removeAttribute('data-circle-source-pattern');if(node.isConnected)enqueue(node);}
                sourceMarked.clear();
                for (const record of records) {
                  const owner=(record.target.nodeType===1?record.target:record.target.parentElement)?.closest('[data-circle-google-composer]');
                  if (record.type === 'attributes') {dirty.add(record.target);enqueue(owner||record.target);}
                  else if(record.type==='characterData')enqueue(owner||record.target.parentElement);
                  else if(owner)enqueue(owner);
                  else {if(sourcePatterns.length)enqueue(record.target);for (const node of record.addedNodes) enqueue(node.nodeType===1?node:record.target);}
                }
              });
              function cleanup() {
                stopped = true; observer.disconnect(); if (frame) cancelAnimationFrame(frame);
                queue.length = 0; style.remove();
                sourceMarked.clear();
                document.querySelectorAll(markerSelector).forEach(clearMarkers);
                if (window.__circleGlassCleanup === cleanup) window.__circleGlassCleanup = null;
                if (window.__circleGlassObserver === observer) window.__circleGlassObserver = null;
                window.__circleSourcePatternVersion = null;
              }
              observer.observe(document.documentElement, {childList:true,characterData:true, subtree:true, attributes:true, attributeFilter:['id','role','class','style','src','href','aria-label','title','placeholder','aria-placeholder','data-placeholder','contenteditable'].concat(sourcePatterns.length?['alt']:[])});
              window.__circleGlassObserver = observer; window.__circleGlassCleanup = cleanup;
              window.__circleSourcePatternVersion = sourcePatternVersion;
              enqueue(document.documentElement);
            })();
        """.trimIndent()
    }

    // Hide only the Google header sign-in link, not account links in search results or CAPTCHA controls.
    private val googleSignInCss = """
        :is(#gb,#searchform,#search-form,header,[role=banner]) a:is(
          [href^="https://accounts.google.com/ServiceLogin"],
          [href^="https://accounts.google.com/InteractiveLogin"],
          [href^="https://accounts.google.com/v3/signin"],
          [href^="https://accounts.google.com/signin"]
        ) { display:none !important; }
        [data-circle-google-brand],[data-circle-google-feedback],[data-circle-google-menu] { display:none !important; }
        #qslc > a[aria-label="Go to Google Home"][href^="/?"] { display:none !important; }
        #hplogo,#logo,:is(#gb,#searchform,#search-form,header,[role=banner]) :is(img[alt="Google"],svg[aria-label="Google"],[role=img][aria-label="Google"]) { display:none !important; }
    """.trimIndent()

    private fun css(context: Context, provider: String): String {
        fun rgb(color: Int, alpha: Float = 1f) = "rgba(${Color.red(color)},${Color.green(color)},${Color.blue(color)},$alpha)"
        val foreground = rgb(ThemeSupport.text(context))
        val accent = rgb(ThemeSupport.accent(context))
        val field = rgb(ThemeSupport.copyGlass(context), .35f)
        val border = rgb(ThemeSupport.glassOutline(context), if (ThemeSupport.isDark(context)) .22f else .5f)
        val scheme = if (ThemeSupport.isDark(context)) "dark" else "light"
        val glassTop = rgb(ThemeSupport.glassTop(context), .77f)
        val glassMiddle = rgb(ThemeSupport.copyGlass(context), .70f)
        val glassBottom = rgb(ThemeSupport.glassBottom(context), .60f)
        return """
            :root { color-scheme:$scheme; --circle-ink:$foreground; --circle-accent:$accent; }
            html,body,#gsr,#main,#search,#rso,#center_col,#rcnt,#cnt,#top_nav,[role=main] { background-color:transparent !important; }
            body { color:$foreground !important; }
            [data-circle-glass-panel] { background-color:transparent !important; }
            [data-circle-glass-fade] { background-image:none !important; }
            [data-circle-glass-before]::before,[data-circle-glass-after]::after { background-image:none !important; background-color:transparent !important; }

            [data-circle-glass-ink=theme] { color:$foreground !important; }
            [data-circle-glass-ink=dark] { color:#111111 !important; }
            [data-circle-glass-ink=light] { color:#ffffff !important; }
            :is(#search,#rso,[role=main]) h3 { color:$accent !important; }
            input[type=search],textarea[name=q],input[name=q] { background-color:$field !important; color:$foreground !important; border-color:$border !important; border-radius:24px !important; }
            [data-circle-google-dock] { background:transparent !important; box-shadow:none !important; }
            [data-circle-google-dock]::before,[data-circle-google-dock]::after { background:transparent !important; box-shadow:none !important; }
            [data-circle-google-composer] { background:linear-gradient(135deg,$glassTop,$glassMiddle,$glassBottom) !important; border:1px solid $border !important; border-radius:28px !important; box-shadow:none !important; color:$foreground !important; }
            [data-circle-google-composer] [data-circle-google-composer-layer] { background:transparent !important; box-shadow:none !important; }
            [data-circle-google-composer] [data-circle-google-editor],[data-circle-google-editor] :is(span,div,p) { background-color:transparent !important; color:$foreground !important; box-shadow:none !important; }
            [data-circle-google-composer] :is(textarea,input,[role=textbox]) { caret-color:$accent !important; border-color:transparent !important; }
            [data-circle-google-composer] :is(textarea,input)::placeholder { color:$foreground !important; opacity:.65 !important; }
            [data-circle-google-hint] { color:$foreground !important; opacity:.65 !important; }
            [data-circle-google-composer] :is(button,[role=button]) { background:linear-gradient(135deg,$glassTop,$glassBottom) !important; color:$foreground !important; border-color:$border !important; border-radius:24px !important; box-shadow:none !important; }
            [data-circle-google-composer] :is(button,[role=button]) :is(svg,span) { color:inherit !important; }
            :is([data-circle-google-control],[data-circle-bing-control]) { background:linear-gradient(135deg,$glassTop,$glassMiddle,$glassBottom) !important; color:$foreground !important; border-color:$border !important; box-shadow:none !important; border-radius:28px !important; }
            [data-circle-bing-brand],[data-circle-bing-menu] { display:none !important; }
            ::selection { background:${rgb(ThemeSupport.accent(context), .38f)}; }

        """.trimIndent()
    }
}
