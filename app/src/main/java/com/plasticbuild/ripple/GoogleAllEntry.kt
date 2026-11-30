package com.plasticbuild.ripple

import android.net.Uri

/** Follow Google's own All tab once, preserving its crop/session context. */
internal object GoogleAllEntry {
    fun isGoogleResult(url:String?):Boolean = SearchPageStyle.provider(url)=="google" && Uri.parse(url).path=="/search"
    fun isAll(url:String?):Boolean = isGoogleResult(url) && Uri.parse(url).getQueryParameter("udm") in setOf(null,"0") && Uri.parse(url).getQueryParameter("tbm").isNullOrEmpty()
    val script = """
        (() => {
          if (location.protocol !== 'https:' || !['google.com','www.google.com'].includes(location.hostname) || location.pathname !== '/search') return;
          if (window.__circleAllEntryStarted) return;
          window.__circleAllEntryStarted = true;
          let stopped = false, frame = 0, timer = 0;
          function destination(anchor) {
            try { const url = new URL(anchor.href, location.href);
              return url.protocol === 'https:' && !url.username && !url.password && ['google.com','www.google.com'].includes(url.hostname) && url.pathname === '/search' ? url : null;
            } catch (_) { return null; }
          }
          function stop() { stopped = true; observer.disconnect(); if(frame)cancelAnimationFrame(frame);clearTimeout(timer);document.removeEventListener('click',userChoice,true);document.removeEventListener('pointerdown',interaction,true);document.removeEventListener('keydown',interaction,true); }
          function interaction(event) { if(event.isTrusted&&(event.type==='pointerdown'||['Enter',' ','ArrowLeft','ArrowRight'].includes(event.key)))stop(); }
          function userChoice(event) { if(event.isTrusted&&event.target.closest&&event.target.closest('a[href],button,[role="tab"]'))stop(); }
          function find() {
            frame=0;if(stopped)return;
            if(document.querySelector('iframe[src*="recaptcha"],iframe[src*="hcaptcha"],#captcha-form')){stop();return;}
            const selected=document.querySelector('[role="tablist"] [role="tab"][aria-selected="true"],nav [aria-current]');
            if(selected&&(selected.getAttribute('aria-label')||selected.textContent||'').trim().toLowerCase()==='all'){stop();return;}
            for(const anchor of document.querySelectorAll('a[href]')) {
              if(anchor.closest('#rso,article,[role="dialog"],dialog'))continue;
              const tab=anchor.getAttribute('role')==='tab'||anchor.closest('[role="tablist"],[role="navigation"],nav,#hdtb,#top_nav');
              if(!tab)continue;
              if(anchor.closest('[hidden],[aria-hidden="true"]')||['hidden','collapse'].includes(getComputedStyle(anchor).visibility))continue;
              const label=(anchor.getAttribute('aria-label')||anchor.textContent||'').replace(/\s+/g,' ').trim();
              const url=destination(anchor);
              if(url && label.toLowerCase()==='all' && anchor.getClientRects().length){stop();if(anchor.getAttribute('aria-selected')!=='true'&&!anchor.hasAttribute('aria-current')&&url.href!==location.href)location.assign(url.href);return;}
            }
          }
          const observer=new MutationObserver(()=>{if(!frame&&!stopped)frame=requestAnimationFrame(find);});
          observer.observe(document.documentElement,{childList:true,subtree:true,attributes:true,attributeFilter:['href','aria-label']});
          document.addEventListener('click',userChoice,true);document.addEventListener('pointerdown',interaction,true);document.addEventListener('keydown',interaction,true);timer=setTimeout(stop,15000);find();
        })();
    """.trimIndent()
}
