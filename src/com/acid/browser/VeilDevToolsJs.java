package com.acid.browser;

import android.webkit.WebView;

/**
 * Pure-local, zero-CDN mobile Web DevTools overlay injected into the active WebView.
 * Provides Console (+ JS eval), Elements (DOM &amp; computed style inspector), Storage
 * (localStorage / sessionStorage / document.cookie), and Network (fetch / XHR capture).
 */
public final class VeilDevToolsJs {

    private VeilDevToolsJs() {}

    public static void toggle(WebView wv, boolean darkMode) {
        if (wv == null) return;
        try {
            wv.evaluateJavascript(buildToggleScript(darkMode), null);
        } catch (Throwable ignored) {}
    }

    public static String buildToggleScript(boolean darkMode) {
        String bg = darkMode ? "#111827" : "#FFFFFF";
        String bg2 = darkMode ? "#1F2937" : "#F3F4F6";
        String fg = darkMode ? "#F3F4F6" : "#111827";
        String muted = darkMode ? "#9CA3AF" : "#6B7280";
        String border = darkMode ? "#374151" : "#E5E7EB";
        String accent = "#3B82F6";

        return "(function(){try{"
            + "var HOST_ID='__veil_devtools_host__';"
            + "var existing=document.getElementById(HOST_ID);"
            + "if(existing){existing.style.display=existing.style.display==='none'?'block':'none';return;}"
            + "var state=window.__veilDevState=window.__veilDevState||{logs:[],nets:[],hooked:false};"
            + "function safeStr(v){try{if(v===undefined)return 'undefined';if(v===null)return 'null';"
            + "if(typeof v==='object')return JSON.stringify(v);return String(v);}catch(e){return String(v);}}"
            + "function pushLog(lvl,args){try{var arr=[];for(var i=0;i<args.length;i++)arr.push(safeStr(args[i]));"
            + "state.logs.push({lvl:lvl,msg:arr.join(' '),t:new Date().toLocaleTimeString()});"
            + "if(state.logs.length>200)state.logs.shift();"
            + "if(window.__veilDevRender)window.__veilDevRender();}catch(e){}}"
            + "if(!state.hooked){"
            + "  state.hooked=true;"
            + "  ['log','info','warn','error'].forEach(function(lvl){"
            + "    var orig=console[lvl];"
            + "    console[lvl]=function(){pushLog(lvl,arguments);if(orig)return orig.apply(console,arguments);};"
            + "  });"
            + "  window.addEventListener('error',function(ev){pushLog('error',[ev.message+' @'+(ev.lineno||0)]);});"
            + "  if(window.fetch){var oFetch=window.fetch;window.fetch=function(input,init){"
            + "    var url=typeof input==='string'?input:(input&&input.url||'');var m=(init&&init.method)||'GET';var t0=Date.now();"
            + "    return oFetch.apply(this,arguments).then(function(res){"
            + "      state.nets.push({m:m,u:url,s:res.status,d:(Date.now()-t0)+'ms'});"
            + "      if(state.nets.length>120)state.nets.shift();if(window.__veilDevRender)window.__veilDevRender();return res;"
            + "    },function(err){"
            + "      state.nets.push({m:m,u:url,s:'ERR',d:(Date.now()-t0)+'ms'});"
            + "      if(state.nets.length>120)state.nets.shift();if(window.__veilDevRender)window.__veilDevRender();throw err;"
            + "    });"
            + "  };}"
            + "  var oOpen=XMLHttpRequest.prototype.open,oSend=XMLHttpRequest.prototype.send;"
            + "  XMLHttpRequest.prototype.open=function(m,u){this.__vdM=m;this.__vdU=u;return oOpen.apply(this,arguments);};"
            + "  XMLHttpRequest.prototype.send=function(){var x=this,t0=Date.now();"
            + "    x.addEventListener('loadend',function(){state.nets.push({m:x.__vdM||'GET',u:x.__vdU||'',s:x.status,d:(Date.now()-t0)+'ms'});"
            + "    if(state.nets.length>120)state.nets.shift();if(window.__veilDevRender)window.__veilDevRender();});"
            + "    return oSend.apply(this,arguments);};"
            + "}"
            + "var host=document.createElement('div');host.id=HOST_ID;"
            + "host.style.cssText='position:fixed;left:0;right:0;bottom:0;z-index:2147483647;font-family:system-ui,-apple-system,sans-serif;';"
            + "var root=host.attachShadow?host.attachShadow({mode:'open'}):host;"
            + "var wrap=document.createElement('div');"
            + "wrap.style.cssText='background:" + bg + ";color:" + fg + ";border-top:1px solid " + border + ";height:46vh;display:flex;flex-direction:column;font-size:12px;box-shadow:0 -4px 20px rgba(0,0,0,.22);';"
            + "var bar=document.createElement('div');"
            + "bar.style.cssText='display:flex;align-items:center;gap:4px;padding:6px 8px;background:" + bg2 + ";border-bottom:1px solid " + border + ";';"
            + "var tabs=['Console','Elements','Storage','Network'];var curTab='Console';var body=document.createElement('div');"
            + "body.style.cssText='flex:1;overflow:auto;padding:8px;font-family:ui-monospace,monospace;font-size:11px;line-height:1.45;';"
            + "var tabBtns={};"
            + "function selTab(t){curTab=t;Object.keys(tabBtns).forEach(function(k){"
            + "  tabBtns[k].style.background=k===t?'" + accent + "':'transparent';"
            + "  tabBtns[k].style.color=k===t?'#fff':'" + fg + "';"
            + "});render();}"
            + "tabs.forEach(function(t){var b=document.createElement('button');b.textContent=t;"
            + "  b.style.cssText='border:none;border-radius:6px;padding:4px 8px;font-size:11px;font-weight:600;cursor:pointer;';"
            + "  b.onclick=function(){selTab(t);};tabBtns[t]=b;bar.appendChild(b);});"
            + "var sp=document.createElement('div');sp.style.flex='1';bar.appendChild(sp);"
            + "var btnPick=document.createElement('button');btnPick.textContent='Inspect';"
            + "btnPick.style.cssText='border:1px solid " + border + ";background:transparent;color:" + fg + ";border-radius:6px;padding:3px 7px;font-size:11px;';"
            + "var picking=false;var pickedEl=document.body;"
            + "function onPickClick(ev){if(!picking)return;ev.preventDefault();ev.stopPropagation();"
            + "  picking=false;btnPick.style.background='transparent';btnPick.style.color='" + fg + "';"
            + "  pickedEl=ev.target;document.removeEventListener('click',onPickClick,true);selTab('Elements');}"
            + "btnPick.onclick=function(){picking=!picking;btnPick.style.background=picking?'" + accent + "':'transparent';"
            + "  btnPick.style.color=picking?'#fff':'" + fg + "';"
            + "  if(picking)document.addEventListener('click',onPickClick,true);else document.removeEventListener('click',onPickClick,true);};"
            + "bar.appendChild(btnPick);"
            + "var btnClr=document.createElement('button');btnClr.textContent='Clear';"
            + "btnClr.style.cssText='border:1px solid " + border + ";background:transparent;color:" + fg + ";border-radius:6px;padding:3px 7px;font-size:11px;';"
            + "btnClr.onclick=function(){state.logs=[];state.nets=[];render();};bar.appendChild(btnClr);"
            + "var btnX=document.createElement('button');btnX.textContent='✕';"
            + "btnX.style.cssText='border:none;background:transparent;color:" + muted + ";font-size:14px;padding:2px 6px;';"
            + "btnX.onclick=function(){host.style.display='none';};bar.appendChild(btnX);"
            + "var evalRow=document.createElement('div');"
            + "evalRow.style.cssText='display:flex;gap:6px;padding:6px 8px;border-top:1px solid " + border + ";background:" + bg2 + ";';"
            + "var inp=document.createElement('input');inp.placeholder='> Run JavaScript...';"
            + "inp.style.cssText='flex:1;background:" + bg + ";color:" + fg + ";border:1px solid " + border + ";border-radius:6px;padding:5px 8px;font-family:monospace;font-size:11px;';"
            + "var btnRun=document.createElement('button');btnRun.textContent='Run';"
            + "btnRun.style.cssText='background:" + accent + ";color:#fff;border:none;border-radius:6px;padding:5px 10px;font-size:11px;font-weight:600;';"
            + "function runExpr(){var c=inp.value.trim();if(!c)return;pushLog('log',['> '+c]);"
            + "  try{var r=(0,eval)(c);pushLog('info',['< '+safeStr(r)]);}catch(e){pushLog('error',[e.message||e]);}inp.value='';}"
            + "btnRun.onclick=runExpr;inp.onkeydown=function(e){if(e.key==='Enter')runExpr();};"
            + "evalRow.appendChild(inp);evalRow.appendChild(btnRun);"
            + "function esc(s){return String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;');}"
            + "function render(){"
            + "  evalRow.style.display=(curTab==='Console')?'flex':'none';"
            + "  if(curTab==='Console'){"
            + "    body.innerHTML=state.logs.length?state.logs.map(function(l){"
            + "      var c=l.lvl==='error'?'#EF4444':(l.lvl==='warn'?'#F59E0B':'" + fg + "');"
            + "      return '<div style=\"padding:3px 0;border-bottom:1px solid " + border + ";color:'+c+'\">['+esc(l.t)+'] '+esc(l.msg)+'</div>';"
            + "    }).join(''):'<div style=\"color:" + muted + "\">No console output yet.</div>';"
            + "  }else if(curTab==='Elements'){"
            + "    var el=pickedEl||document.body;var cs=el?getComputedStyle(el):null;"
            + "    var info=el?('<div style=\"font-weight:bold;color:" + accent + "\">&lt;'+el.tagName.toLowerCase()+(el.id?'#'+el.id:'')+'&gt;</div>'"
            + "      +'<div style=\"margin:4px 0;color:" + muted + "\">class: '+esc(el.className||'-')+'</div>'"
            + "      +(cs?'<div>display: '+cs.display+' | pos: '+cs.position+' | size: '+Math.round(el.getBoundingClientRect().width)+'x'+Math.round(el.getBoundingClientRect().height)+'</div>':'')"
            + "      +'<pre style=\"white-space:pre-wrap;word-break:break-all;background:" + bg2 + ";padding:6px;border-radius:6px;margin-top:6px\">'+esc((el.outerHTML||'').slice(0,1200))+'</pre>'):'No element';"
            + "    body.innerHTML=info;"
            + "  }else if(curTab==='Storage'){"
            + "    var ls='';try{for(var i=0;i<localStorage.length;i++){var k=localStorage.key(i);ls+='<div><b>'+esc(k)+'</b>: '+esc(localStorage.getItem(k))+'</div>';}}catch(e){}"
            + "    var ss='';try{for(var j=0;j<sessionStorage.length;j++){var sk=sessionStorage.key(j);ss+='<div><b>'+esc(sk)+'</b>: '+esc(sessionStorage.getItem(sk))+'</div>';}}catch(e){}"
            + "    body.innerHTML='<div style=\"font-weight:bold;color:" + accent + "\">Cookies</div><div style=\"word-break:break-all;margin-bottom:8px\">'+esc(document.cookie||'(empty)')+'</div>'"
            + "      +'<div style=\"font-weight:bold;color:" + accent + "\">localStorage</div><div style=\"margin-bottom:8px\">'+(ls||'(empty)')+'</div>'"
            + "      +'<div style=\"font-weight:bold;color:" + accent + "\">sessionStorage</div><div>'+(ss||'(empty)')+'</div>';"
            + "  }else{"
            + "    body.innerHTML=state.nets.length?state.nets.slice().reverse().map(function(n){"
            + "      return '<div style=\"padding:3px 0;border-bottom:1px solid " + border + "\"><b>'+esc(n.m)+'</b> ['+esc(n.s)+'] '+esc(n.d)+' — '+esc(n.u)+'</div>';"
            + "    }).join(''):'<div style=\"color:" + muted + "\">No fetch/XHR requests captured yet.</div>';"
            + "  }"
            + "}"
            + "window.__veilDevRender=render;"
            + "wrap.appendChild(bar);wrap.appendChild(body);wrap.appendChild(evalRow);root.appendChild(wrap);"
            + "(document.body||document.documentElement).appendChild(host);selTab('Console');"
            + "}catch(e){}})();";
    }
}
