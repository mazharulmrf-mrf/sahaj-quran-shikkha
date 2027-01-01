#!/usr/bin/env python3
"""Patch the exported preview HTML for the Android APK (v3.0+).

The web preview stores bulk-downloaded tilawat in Cache Storage. Inside
the APK that would duplicate every file (native cache + WebView cache)
and Cache Storage may not even exist on a file:// origin. When the
native AndroidBridge is present, route download-all / counts / delete /
cache-info / clear through native storage instead. On the web (no
bridge) behaviour is unchanged.

Usage: patch_native_download.py <index.html>   (patched in place)
"""
import sys

path = sys.argv[1]
s = open(path, encoding="utf-8").read()

def rep(old, new):
    global s
    assert s.count(old) == 1, f"expected exactly 1 occurrence, got {s.count(old)}: {old[:90]!r}"
    s = s.replace(old, new)

NATIVE = 'window.AndroidBridge&&AndroidBridge.downloadAudio'

# 1) Cache info: report native cache in the APK.
rep(
    '''  const sum=document.querySelector('[data-set-summary="cache"]');
  if(!el)return;''',
    '''  const sum=document.querySelector('[data-set-summary="cache"]');
  if(!el)return;
  if(window.AndroidBridge&&AndroidBridge.audioCacheInfo){
    try{
      const parts=String(AndroidBridge.audioCacheInfo()).split(",");
      const n=+parts[0]||0,total=+parts[1]||0;
      el.innerHTML=n
        ?(LANG==="en"?"Saved audio: <b>"+bn(n)+" clips</b> · about <b>"+fmtSize(total)+"</b> — these play without internet."
          :"সেভ করা অডিও: <b>"+bn(n)+"টি</b> · প্রায় <b>"+fmtSize(total)+"</b> — এগুলো ইন্টারনেট ছাড়াই বাজবে।")
        :(LANG==="en"?"No audio saved yet — tap a letter or word once and it will be saved."
          :"এখনো কোনো অডিও সেভ হয়নি — অক্ষর বা শব্দে প্রথমবার ট্যাপ করলেই সেভ হয়ে যাবে।");
      if(sum)sum.textContent=n
        ?bn(n)+(LANG==="en"?" clips · ":"টি · ")+fmtSize(total)
        :(LANG==="en"?"None saved":"সেভ নেই");
      return;
    }catch(e){}
  }''')

# 2) Offline line: the APK itself is bundled, so it always opens offline.
rep('let ready=!!window.__offlineReady;',
    'let ready=!!window.__offlineReady||!!(window.AndroidBridge&&AndroidBridge.audioCacheInfo);')

# 3) Playback: in the APK the native intercept serves/downloads audio;
#    do not keep a second copy in Cache Storage, and let cached files
#    play even when navigator.onLine is false.
rep(
    '''async function resolveSrc(url){
  if(!cacheable(url)||!("caches" in window)){''',
    '''async function resolveSrc(url){
  if(window.AndroidBridge&&AndroidBridge.downloadAudio){
    return{src:url,cached:false};
  }
  if(!cacheable(url)||!("caches" in window)){''')

# 4) Prefetch: warm the native cache without a Cache Storage copy.
rep(
    '''function prefetchClip(url){
  if(!cacheable(url)||!("caches" in window)||!navigator.onLine)return;''',
    '''function prefetchClip(url){
  if(window.AndroidBridge&&AndroidBridge.downloadAudio){
    if(navigator.onLine)fetch(url,{mode:"cors"}).catch(()=>{});
    return;
  }
  if(!cacheable(url)||!("caches" in window)||!navigator.onLine)return;''')

# 5) Clear-cache button also clears native storage.
rep(
    'try{if("caches" in window)await caches.delete(AUDIO_CACHE);}catch(err){}',
    'try{if("caches" in window)await caches.delete(AUDIO_CACHE);}catch(err){}'
    'try{if(window.AndroidBridge&&AndroidBridge.clearAudioCache)AndroidBridge.clearAudioCache();}catch(err){}')

# 6) Download-all helpers + native counts.
rep(
    'async function dlRefreshCounts(){',
    '''const NATIVE_DL=!!(''' + NATIVE + ''');
window.__nativeDlCallbacks={};
let __nativeDlSeq=0;
window.__nativeDlDone=(id,ok)=>{
  const cb=window.__nativeDlCallbacks[id];
  if(cb){delete window.__nativeDlCallbacks[id];cb(!!ok);}
};
function nativeDownload(url){
  return new Promise(res=>{
    const id=++__nativeDlSeq;
    window.__nativeDlCallbacks[id]=res;
    try{AndroidBridge.downloadAudio(url,id);}
    catch(e){delete window.__nativeDlCallbacks[id];res(false);}
  });
}
async function dlRefreshCounts(){
  if(NATIVE_DL){
    if(!DL.running){
      try{
        const counts={};
        for(const q of QARIS)counts[q[0]]=AndroidBridge.countCached(dlPrefix(q[0]),DL_TOTAL);
        DL.counts=counts;
      }catch(e){}
    }
    dlPaint();return;
  }''')

# 7) One file: native download instead of fetch + cache.put.
rep(
    '''async function dlFetchOne(cache,url){
  for(let attempt=0;attempt<2;attempt++){''',
    '''async function dlFetchOne(cache,url){
  if(NATIVE_DL){
    for(let attempt=0;attempt<2;attempt++){
      if(await nativeDownload(url))return "ok";
    }
    return "fail";
  }
  for(let attempt=0;attempt<2;attempt++){''')

# 8) dlStart: Cache Storage is not required in the APK; resume list
#    comes from native storage.
rep('if(!("caches" in window)){DL.msg=t("dlNoCache");dlPaint();return;}',
    'if(!NATIVE_DL&&!("caches" in window)){DL.msg=t("dlNoCache");dlPaint();return;}')
rep(
    '''    const cache=await caches.open(AUDIO_CACHE);
    const have=new Set((await cache.keys()).map(r=>r.url));
    const prefix=dlPrefix(q[0]);''',
    '''    const prefix=dlPrefix(q[0]);
    const cache=NATIVE_DL?null:await caches.open(AUDIO_CACHE);
    const have=new Set(NATIVE_DL
      ?(AndroidBridge.cachedGlobals(prefix,DL_TOTAL)||"").split(",").filter(Boolean).map(g=>prefix+g+".mp3")
      :(await cache.keys()).map(r=>r.url));''')

# 9) Delete one qari's downloads from native storage.
rep(
    '''async function dlDelete(){
  if(DL.running||!("caches" in window))return;
  const q=dlQari(),prefix=dlPrefix(q[0]);''',
    '''async function dlDelete(){
  if(DL.running)return;
  const q=dlQari(),prefix=dlPrefix(q[0]);
  if(NATIVE_DL){
    try{AndroidBridge.deleteCached(prefix,DL_TOTAL);}catch(e){}
    DL.counts[q[0]]=0;DL.msg="";
    renderSettings();
    updateCacheInfo();
    toast(t("dlDeleted"));
    return;
  }
  if(!("caches" in window))return;''')

open(path, "w", encoding="utf-8").write(s)
print("patched", path, len(s.encode("utf-8")), "bytes")
