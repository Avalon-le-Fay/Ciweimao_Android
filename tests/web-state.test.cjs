'use strict';
// Exercise the same inline functions as the APK and LAN page. No browser or network is required.
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const assert = require('node:assert/strict');
const {test} = require('node:test');
const html = fs.readFileSync(path.join(__dirname, '../web/index.html'), 'utf8');

function source(begin,end) {
  const start = html.indexOf(begin);
  const stop = html.indexOf(end,start+begin.length);
  assert(start>=0 && stop>start, begin+' … '+end);
  return html.slice(start,stop);
}

function setup(code,overrides={}) {
  const nodes = new Map();
  const $ = key => {
    if (!nodes.has(key)) nodes.set(key,{
      style:{}, dataset:{}, value:'', prepend(){}, querySelector(){return null;},
      events:{},parentNode:{style:{}},classList:{toggle(){}},
      focus(){},addEventListener(name,callback){this.events[name]=callback;},
      setAttribute(key,value){this[key]=value;}
    });
    return nodes.get(key);
  };
  const messages = [];
  const ctx = vm.createContext({
    window:{},document:{hidden:false,getElementById:id=>$('#'+id)},
    $,messages,toast:msg=>messages.push(msg),esc:String,clearTimeout(){},setTimeout(){},
    outFilter:'all',localBooks:[],loadSources:async()=>true,
    ...overrides
  });
  vm.runInContext(source('const cwmStorage=', '// 原生 APK WebView 的纯表现层标记')+code,ctx);
  return ctx;
}

const requestIds=source('const pageId=', 'function postJson(');
const sourceDetails=source('function sourcePaths(', 'let localTaskRevision=');
const split=source('function splitPayload()', 'function setImportMode(');

test('a recognised local title does not imply its cached chapters have matching files',()=>{
  const {localCacheBadge:badge}=setup(source('function localCacheBadge(', 'function renderLocal('));
  const book={chapters_cached:425,unknown:false};
  assert.match(badge(book),/pending.*待检查配对/);
  assert.match(badge({...book,chapters_paired:0}),/pending.*未匹配到配套文件/);
  assert.match(badge({...book,chapters_paired:424}),/pending.*424\/425/);
  assert.match(badge({...book,chapters_paired:425}),/ready.*425\/425/);
  assert.match(badge({...book,chapters_cached:0,chapters_paired:0}),/pending.*暂无缓存/);
  assert.match(badge({...book,unknown:true,chapters_paired:425}),/待同步书名/);
});

test('Root confirmation submits the original paths once, ignoring other or repeated callbacks',async()=>{
  let id;
  const posted=[];
  const ctx=setup(requestIds+split+
    source('function nativeRootBridgeAvailable()', '\nif(!nativeRootBridgeAvailable()){'),{
    pageRevision:0,window:{CwmAndroid:{confirmRootImport:value=>{id=value;}}},
    api:async (url,request)=>{posted.push([url,JSON.parse(request.body)]);return {ok:true};},
    finishCacheImport:async()=>{}
  });
  const paths = dir => ['db','books','keys'].forEach(key=>{
    ctx.$('#split-'+key+'-input').value=dir+'/'+key;
  });
  paths('/A');
  const importing=ctx.$('#btn-root-import').onclick();
  assert.ok(id);
  paths('/B');
  await ctx.window.cwmConfirmRootImport('wrong','');
  assert.equal(posted.length,0);
  await ctx.window.cwmConfirmRootImport(id,'');
  await ctx.window.cwmConfirmRootImport(id,'');
  await importing;
  assert.deepEqual(posted,[['/api/root_import',{db_path:'/A/db',books_path:'/A/books',keys_path:'/A/keys'}]]);
  const cancel=ctx.$('#btn-root-import').onclick();
  await ctx.window.cwmConfirmRootImport(id,'取消');
  await cancel;
  assert.equal(posted.length,1);
  assert.equal(ctx.$('#btn-root-import').disabled,false);
});

test('a probe of A cannot import path B',async()=>{
  let posts=0;
  const ctx=setup(sourceDetails+split+source('function renderSplitProbe(', 'function nativeRootBridgeAvailable('),{
    splitSourceCard:()=>'/A/db',api:()=>{posts++;},finishCacheImport:async()=>{}
  });
  ctx.$('#split-db-input').value='/A/db';
  ctx.renderSplitProbe({resolved:{database:'/A/db',books:'/A/books',keys:'/A/keys'}},ctx.splitPayload());
  ctx.$('#split-db-input').value='/B/db';
  await ctx.$('#btn-import-split-result').onclick();
  assert.equal(ctx.$('#split-result').innerHTML,'');
  assert.equal(posts,0);
});

test('a changed cache revision invalidates confirmation even if the same ID remains',async()=>{
  const requests=[];
  let confirm;
  const ctx=setup(sourceDetails+source("$('#btn-local-delete').onclick=", "$('#btn-manual-go').onclick="),{
    cacheRevision:'rev1',cacheSourceDelete:false,stateRequestId:0,selected:new Set(['12']),
    confirmDialog:opts=>new Promise(resolve=>{confirm=resolve;ctx.dialog=opts;}),
    api:async(url,req)=>{
      requests.push(JSON.parse(req.body));
      return {ok:true,deleted:['12'],staged_cleanup_ok:false};
    },
    applyLocalLists(){}
  });
  const remove=ctx.$('#btn-local-delete').onclick;
  const old=remove();
  assert.match(ctx.dialog.messageHtml,/仅删除内部副本/);
  ctx.cacheRevision='rev2';confirm(true);await old;
  assert.equal(requests.length,0);
  const current=remove();
  confirm(true);await current;
  assert.deepEqual(requests,[{ids:['12'],cache_revision:'rev2',local_only:true}]);
  assert.match(ctx.messages.at(-1),/原来源部分暂存/);
});

const output=source('function outputDownloadUrl(', '// 批量删除');
const reportOutput=source('function showExportReport(', "$('#btn-out-export').onclick=");
const files=()=>[{name:'A.txt',version:'a'},{name:'B.epub',version:'b'}];
test('delete requires the confirmed output versions and leaves a later selection intact',async()=>{
  let confirm,posted;
  const ctx=setup(output+source('// 批量删除\n', '// 导出目录与自动清理设置'),{
    allOutputs:files(),outSel:new Set(['A.txt']),
    confirmDialog:()=>new Promise(resolve=>{confirm=resolve;}),
    postJson:async(url,body)=>{posted=JSON.parse(JSON.stringify(body));return {ok:true,deleted:['A.txt'],failed:[]};},
    renderOut(){},loadState(){}
  });
  const remove=ctx.$('#btn-out-delete').onclick;
  const old=remove();
  ctx.allOutputs[0].version='a2';confirm(true);await old;
  assert.equal(posted,undefined);
  const current=remove();
  confirm(true);await current;
  assert.deepEqual(posted,{names:['A.txt'],expected_versions:{'A.txt':'a2'}});
  ctx.outSel.add('A.txt');
  ctx.allOutputs[0].version='a3';
  ctx.finishOutputSelection(posted,['A.txt']);
  assert.deepEqual([...ctx.outSel],['A.txt']);
});

test('export uses displayed cleanup and path, preserves failed optional content for retry',async()=>{
  let body;
  const ctx=setup(output+source('// 批量导出到已设置目录','// 下载到发起请求的当前设备'),{
    allOutputs:files(),outSel:new Set(['A.txt','B.epub']),
    exportCleanupSaving:false,exportDir:'/D',exportAutoCleanup:false,exportOptions:{images:true},
    renderOut(){},api:async(url,request)=>{
      body=JSON.parse(request.body);
      return {ok:true,copied:body.names,dst:'/D',failed:[],optional_missing:['图片/B']};
    }
  });
  await ctx.$('#btn-out-export').onclick();
  assert.deepEqual(body,{
    names:['A.txt','B.epub'],expected_versions:{'A.txt':'a','B.epub':'b'},dst:'/D',
    options:{images:true},expected_auto_cleanup:false,expected_export_dir:'/D'
  });
  assert.deepEqual([...ctx.outSel],['B.epub']);
  assert.match(ctx.messages.at(-1),/图片\/B/);
});

test('SAF ignores an unrelated reply and only deselects successfully saved files',async()=>{
  let id,versions;
  const ctx=setup(output+reportOutput+requestIds+source('let nativeDownload=null;', 'function nativeDownloadBridge(')+
    source('window.cwmNativeDownloadResult=', 'const nativeDirButton=')+
    source('async function downloadSelectedOutputsToCurrentDevice()', "$('#btn-out-download').onclick="),{
    allOutputs:files(),outSel:new Set(['A.txt','B.epub']),exportOptions:{},
    nativeDownloadBridge:()=>({downloadOutputs(names,opts){id=JSON.parse(opts).request_id;versions=JSON.parse(opts).expected_versions;}}),
    renderOut(){},mkIcon(){},loadNativeDownloadDirectory(){}
  });
  await ctx.downloadSelectedOutputsToCurrentDevice();
  const result=ctx.window.cwmNativeDownloadResult;
  assert.ok(id);
  assert.deepEqual(versions,{'A.txt':'a','B.epub':'b'});
  assert.equal(result({batch:true,type:'completed',request_id:'old',clear_selection:true}),false);
  assert.equal(ctx.outSel.size,2);
  result({batch:true,type:'error',request_id:id,saved_names:['B.epub'],files:['B-1.epub'],failed_names:['A.txt'],error:'no space'});
  assert.deepEqual([...ctx.outSel],['A.txt']);
  assert.equal(ctx.$('#btn-out-download').disabled,false);
  assert.equal(ctx.$('#save-report').hidden,false);
  assert.match(ctx.$('#save-report-body').textContent,/保存失败\n• A.txt/);
  assert.match(ctx.$('#save-report-body').textContent,/已保存\n• B-1.epub/);
});

test('SMS preserves the selected area for local and international input, including the session key',()=>{
  const ctx=setup(requestIds+source('let phoneSmsPending=', 'async function submitPhoneSms('),{
    _ver:()=> '2.9.366',authPayload:p=>p
  });
  ctx.$('#phone-sms-consent').checked=true;
  ctx.$('#code-name').value='+852 12345678';
  const area=ctx.$('#phone-area');
  Object.assign(area,{value:'2',selectedIndex:0,options:[{dataset:{code:'852'}}]});
  const a=ctx.phoneSmsContext();
  assert.equal(a.payload.phone_number,'2-12345678');
  ctx.$('#code-name').value='12345678';
  assert.equal(ctx.phoneSmsContext().key,a.key);
  area.value='3';ctx.invalidatePhoneSms();
  assert.notEqual(ctx.phoneSmsContext().key,a.key);
  area.value='2';ctx.invalidatePhoneSms();
  assert.equal(ctx.phoneSmsCurrent(a.key),false);
});

test('a stale shelf cannot replace the current list or survive a failed refresh',async()=>{
  const calls=[];
  const ctx=setup(source('let shelfBooks=[],shelfRequestId=', 'const SHELF_RENDER_BATCH=')+
    'function renderShelf(){record(shelfBooks[0]);}',{
    authApi:()=>new Promise(resolve=>calls.push(resolve)),record:value=>{ctx.shown=value;},
    authFailureText:e=>e.message,loginRevision:'A',shelfSearchTimer:null,shelfRenderGeneration:0
  });
  const a=ctx.loadShelf();
  ctx.loginRevision='B';
  const b=ctx.loadShelf();
  calls[1]({ok:true,books:['B'],login_revision:'B',warnings:['partial']});await b;
  calls[0]({ok:true,books:['A'],login_revision:'A'});await a;
  assert.equal(ctx.shown,'B');
  assert.equal(ctx.$('#shelf-warning').textContent,'partial');
  const c=ctx.loadShelf();
  calls[2]({ok:false,error:'offline'});await c;
  assert.equal(vm.runInContext('shelfBooks.length',ctx),0);
  assert.match(ctx.$('#shelf-list').innerHTML,/offline/);
});

test('wallet separates cookies and tokens, while a missing price never implies free access',()=>{
  const ctx=setup(source('function showWallet(', 'async function onStatus(')+
    source('function chapMoney(', 'function cwmCheckMarkup(')+
    source('function chapterItem(', 'function renderChapterSelection('));
  ctx.showWallet({hlb:'100',ordinary_hlb:'70',gift_hlb:'30'});
  assert.equal(ctx.$('#on-hlb').textContent,'70');
  assert.equal(ctx.$('#on-gift').textContent,'30');
  ctx.showWallet({hlb:'100'});
  assert.equal(ctx.$('#on-hlb').textContent,'—');
  const unknown=ctx.chapterItem({access:'locked',price_unknown:true,unit_hlb:null},1);
  assert.equal(unknown.label,'价格未知');
  assert.equal(ctx.chapterGroupPrice([unknown],0),'价格未知');
  assert.equal(ctx.chapterItem({access:'owned',unit_hlb:'15'},2).label,'已购');
  assert.equal(ctx.chapterItem({access:'free',unit_hlb:'0'},3).label,'免费');
});

test('chapter picker binds the displayed login and ignores a different login in the reply',async()=>{
  let posted,rendered=false;
  const ctx=setup(source('async function loadChapterTree(', '/* 建树'),{
    _chapSeq:0,loginRevision:'original',
    authApi:async(url,request)=>{
      posted=JSON.parse(request.body);
      return {ok:true,book_id:'5',login_revision:'new',divisions:[]};
    },renderAfterOpen(){rendered=true;}
  });
  await ctx.loadChapterTree('5');
  assert.deepEqual(posted,{book_id:'5',login_revision:'original'});
  assert.equal(rendered,false);
  assert.match(ctx.$('#chap-list').innerHTML,/登录已变化/);
});

const verification=source('let _pendingGeetest=', '// 账号登录提交')+
  source('let downloadVerificationBusy=', '// ===== Download human verification continuation end');
const verifyTask={task_id:'t',status:'verification',verification:{session_id:'s'}};

test('a LAN browser cannot automatically cancel phone verification',async()=>{
  let posts=0;
  const ctx=setup(verification,{authApi:async()=>{posts++;return {ok:true};}});
  await ctx.handleDownloadVerification([verifyTask]);
  await ctx.handleDownloadVerification([verifyTask]);
  assert.equal(posts,0);
  assert.equal(ctx.messages.length,1);
  assert.match(ctx.messages[0],/APK/);
});

test('only an explicit cancellation submits cancel and a second verification can still run',async()=>{
  const posted=[];
  let error='极验组件加载失败';
  const ctx=setup(verification,{
    authFailureText:e=>e.message,
    window:{CwmAndroid:{showGeetest(raw){
      ctx.window.cwmGeetestResult({...JSON.parse(raw),ok:!error,error});
    }}},
    authApi:async(url,opts)=>{posted.push(JSON.parse(opts.body));return {ok:true};}
  });
  await ctx.handleDownloadVerification([verifyTask]);
  assert.equal(posted.length,0);
  error='已取消人机验证';
  await ctx.handleDownloadVerification([{...verifyTask,verification:{session_id:'s2'}}]);
  assert.deepEqual(posted[0],{task_id:'t',session_id:'s2',cancel:true});
  error='';
  await ctx.handleDownloadVerification([{...verifyTask,verification:{session_id:'s3'}}]);
  assert.equal(posted[1].geetest.session_id,'s3');
});

const polling=source('function scheduleOnlinePoll(', '// 面板：渲染所有任务');
const submit=requestIds+source('const pendingDownloads=', '// ===== 指定章节弹窗');
function taskPage(overrides){
  return setup(submit+polling,{
    pendingOutputSync:new Set(),_outputsSyncedForDoneTasks:new Set(),
    loginRevision:'r1',onPolling:false,onlinePollTimer:null,onlinePollResume:null,onlineTaskRevision:null,
    updateDlFab(){},isDlSheetVisible:()=>false,handleDownloadVerification(){},
    ...overrides
  });
}

test('a failed poll uses bounded retries and can be resumed when visible',async()=>{
  const timers=[];
  let calls=0;
  const ctx=taskPage({
    pollApi:async()=>{if(++calls<3)throw Error('offline');return {tasks:[],running:false};},
    setTimeout:(fn,ms)=>{timers.push([fn,ms]);return timers.length;}
  });
  await ctx.onlinePoll();
  assert.equal(ctx.onPolling,true);
  await timers[0][0]();
  assert.deepEqual(timers.map(t=>t[1]),[700,1400]);
  ctx.document.hidden=true;
  await timers[1][0]();
  assert.equal(calls,2);
  ctx.document.hidden=false;
  await ctx.onlinePoll();
  assert.equal(calls,3);
  assert.equal(ctx.onPolling,false);
});

test('a lost enqueue reply is matched by request ID without a second submission',async()=>{
  const sent=[];
  let task,reads=0;
  const ctx=taskPage({
    fetchJsonWithTimeout:async(url,req)=>{
      task=JSON.parse(req.body);
      sent.push(task);
      throw Error('lost');
    },
    pollApi:async()=>{
      const id=++reads===1?'another':task.request_id;
      return {tasks:[{task_id:'t',book_id:'42',request_id:id,status:'running'}],running:true};
    }
  });
  await ctx.onlineDownload('42','','Book',['1','3']);
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(sent.length,1);
  assert.equal(sent[0].login_revision,'r1');
  assert.deepEqual(sent[0].chapter_ids,['1','3']);
  assert.match(sent[0].request_id,/^[A-Za-z0-9_-]{8,80}$/);
  await ctx.onlineDownload('42');
  assert.equal(sent.length,1);
  await ctx.onlinePoll();
  assert.equal(vm.runInContext('pendingDownloads.size',ctx),0);
  await ctx.onlineDownload('42');
  assert.equal(sent.length,2);
  assert.notEqual(sent[0].request_id,sent[1].request_id);
});

test('distinct tasks for one book remain distinct, repeated snapshots and reloads are deduplicated',()=>{
  let saved;
  const code=source('function _downloadTaskKey(', 'async function syncCompletedOutputs(')+
    source('const _loggedTaskKeys=', 'function formatResultText(');
  const storage={getItem:key=>key==='cwm-dllog'?saved:null,setItem:(key,value)=>{saved=value;}};
  for(let reload=0;reload<2;reload++){
    const ctx=setup(code,{localStorage:storage});
    for(const id of ['a','a','b'])ctx.logTaskOnce({task_id:id,book_id:'1',message:'ok'});
  }
  assert.deepEqual(JSON.parse(saved).map(row=>row.key),['b','a']);
});

test('a failed state refresh and failed settings refresh both retry the same revision',async()=>{
  let state=0,settings=0;
  const ctx=setup(source('let uiRevision=null','async function loadOutputsFromLegacyState(')+'uiRevision=1;',{
    _onlineStatusRequestId:0,authActionBusy:false,loginRevision:'A',selected:new Set(),
    loginStatusBusy:false,loginRetryAt:0,polling:false,onPolling:false,
    pollApi:async()=>({revision:2}),
    authApi:async()=>{
      if(++state===1)throw Error('offline');
      return {revision:2,local:[],library:[],outputs:[],cache_revision:'c'};
    },
    renderLocal(){},renderLib(){},renderOut(){},async loadSources(){},
    loadExportDir:async()=>{if(++settings===2)ctx.loadExportDir.revision=2;}
  });
  await ctx.checkUiRevision();
  assert.equal(vm.runInContext('uiRevision',ctx),1);
  for(let i=0;i<3;i++)await ctx.checkUiRevision();
  assert.equal(state,2);
  assert.equal(vm.runInContext('uiRevision',ctx),2);
  assert.equal(settings,2);
});

test('update checker uses the release version bounds and rejects collisions',()=>{
  const {versionOf}=setup(source('  function versionOf(text){','  function check(manual){'));
  assert.equal(versionOf('v2.1.6'),20106);
  assert.equal(versionOf('2.1.6'),20106);
  assert.equal(versionOf('v210000.0.0'),2100000000);
  for(const tag of ['v2.01.6','v2.1.100','v2.100.1','v2.1.6-x','v210000.0.1','v0.0.0']){
    assert.equal(versionOf(tag),0,tag);
  }
});

test('automatic checks respect a newly disabled setting and never open the browser',async()=>{
  const timers=[],opened=[];
  let requests=0,enabled=true;
  const ctx=setup(source('/* ===== 标题栏：版本号 + 检查更新','</script>'),{
    document:{querySelector:q=>q==='.titlebar'?{querySelector:()=>null,setAttribute(){}}:null,
      getElementById:()=>({addEventListener(){}}),addEventListener(){}},
    window:{CwmAndroid:{getAppInfo:()=>JSON.stringify({versionName:'2.1.6'}),openExternal:u=>opened.push(u)}},
    localStorage:{getItem:()=>enabled?'1':'0'},setTimeout:(fn,ms)=>{timers.push([fn,ms]);return timers.length;},
    fetch:async()=>{requests++;return {ok:true,json:async()=>({tag_name:'v2.1.7',html_url:'https://example.invalid/new',
      assets:[{name:'test.apk',state:'uploaded',size:123,browser_download_url:'https://example.invalid/new.apk'}]})};}
  });
  const startup=timers.find(([,ms])=>ms===3000)[0];
  enabled=false;startup();
  assert.equal(requests,0);
  enabled=true;ctx.window.cwmCheckUpdate();
  await new Promise(resolve=>setImmediate(resolve));
  startup();
  assert.equal(opened.length,0);
  assert.equal(requests,1);
  ctx.window.cwmCheckUpdate();
  assert.equal(opened.length,1);
});

test('LAN display distinguishes saved state and active listener; browsers cannot change it',async()=>{
  let response={lan_enabled:true,lan_requested:false,lan_urls:['http://example.invalid/']};
  const ctx=setup(source('let networkRequestId=', 'const _optionalScripts=')+
    source('  var canSetLan=', '  function applyAuto(')+
    source('  function displayLan(', '  applyAuto(autoUpdate);'),{
    pollApi:async()=>response,bridge:()=>null,location:{origin:'http://localhost'},
    swLan:{},frLan:{},setSwitch:(el,value)=>{el.value=value;}
  });
  await ctx.refreshNetwork();
  assert.equal(ctx.swLan.disabled,true);
  assert.equal(ctx.swLan.value,false);
  assert.match(ctx.$('#network-lan-url').textContent,/example.invalid/);
  assert.match(ctx.$('#set-lan-hint').textContent,/重启后关闭/);
  ctx.applyLan(true);assert.equal(ctx.swLan.value,false);
  response={lan_enabled:false,lan_requested:true};
  await ctx.refreshNetwork();
  assert.match(ctx.$('#network-lan-url').textContent,/仅本机/);
  assert.match(ctx.$('#fr-lan-hint').textContent,/重启后开启/);
});

test('an expired SMS session can be replaced and the proof stays on the matching send',async()=>{
  const posted=[];
  const ctx=setup(requestIds+source('let phoneSmsPending=', "document.getElementById('phone-area').addEventListener('change',invalidatePhoneSms);"),{
    _ver:()=> '2.9.366',authPayload:p=>p,startResend(){},authFailureText:e=>e.message,
    requestHumanVerification:async challenge=>({session_id:challenge.session_id}),
    authApi:async(url,opts)=>{
      posted.push([url,JSON.parse(opts.body)]);
      return posted.length===1
        ? {ok:false,need_geetest:true,sms_session_id:'fresh',geetest:{session_id:'proof'}}
        : {ok:true,code_sent:true,sms_session_id:'fresh'};
    }
  });
  ctx.$('#phone-sms-consent').checked=true;
  ctx.$('#code-name').value='+852 12345678';
  Object.assign(ctx.$('#phone-area'),{value:'2',selectedIndex:0,options:[{dataset:{code:'852'}}]});
  vm.runInContext("phoneSmsPending={id:'expired',key:phoneSmsContext().key}",ctx);
  await ctx.$('#btn-send-code').onclick();
  const {sms_request_id}=posted[0][1];
  assert.match(sms_request_id,/^[A-Za-z0-9_-]{8,128}$/);
  assert.deepEqual(posted,[
    ['/api/online/phone/send_code',{phone_number:'2-12345678',consent:true,sms_request_id}],
    ['/api/online/phone/send_code',{phone_number:'2-12345678',consent:true,sms_request_id,sms_session_id:'fresh',
      geetest:{session_id:'proof'}}]
  ]);
  assert.equal(vm.runInContext('phoneSmsPending.id',ctx),'fresh');
});

test('late SMS confirmation refreshes the current login instead of accepting stale form values',async()=>{
  let refresh=0;
  const ctx=setup(requestIds+source('let phoneSmsPending=', "document.getElementById('phone-area').addEventListener('change',invalidatePhoneSms);"),{
    _ver:()=> '2.9.366',authPayload:p=>p,onStatus:async()=>{refresh++;},
    authApi:async()=>{
      ctx.$('#code-name').value='+852 88888888';ctx.invalidatePhoneSms();
      return {ok:true,login_revision:'other'};
    }
  });
  ctx.$('#phone-sms-consent').checked=true;
  ctx.$('#code-name').value='+852 12345678';
  ctx.$('#code-val').value='1234';
  Object.assign(ctx.$('#phone-area'),{value:'2',selectedIndex:0,options:[{dataset:{code:'852'}}]});
  vm.runInContext("phoneSmsPending={id:'pending',key:phoneSmsContext().key}",ctx);
  await ctx.$('#btn-code-login').onclick();
  assert.equal(refresh,1);
  assert.equal(vm.runInContext('phoneSmsPending',ctx),null);
});

test('cache deletion only offers the source when every selected book is still there',async()=>{
  const posts=[],dialogs=[],plans=[];
  const paths={database:'/B/db',books:'/B/books',keys:'/B/keys'};
  let choice='local';
  const ctx=setup(sourceDetails+source("$('#btn-local-delete').onclick=", "$('#btn-manual-go').onclick="),{
    cacheRevision:'c',cacheSourcePaths:paths,cacheSourceDelete:true,cacheSourceIds:new Set(['11','12']),
    selected:new Set(['11','12']),stateRequestId:0,
    confirmDialog:async opts=>{dialogs.push(opts);return choice;},
    postJson:async(url,payload)=>{
      plans.push([url,JSON.parse(JSON.stringify(payload))]);
      return {ok:true,source_version:'only-these-books',resolved:paths,source_encrypted_chapters:4,source_keys:3};
    },
    api:async(url,opts)=>{posts.push(JSON.parse(opts.body));return {ok:true,deleted:[]};},
    applyLocalLists(){}
  });
  const remove=ctx.$('#btn-local-delete').onclick;
  await remove();
  choice=true;
  await remove();
  ctx.cacheSourceIds.delete('12');
  await remove();
  assert.deepEqual(dialogs.map(d=>d.offerLocal),[true,true,false]);
  for(const path of Object.values(paths))assert.ok(dialogs[0].messageHtml.includes(path));
  assert.deepEqual(posts.map(p=>p.local_only),[true,false,true]);
  assert.deepEqual(plans,Array(2).fill(['/api/cache/delete/plan',{ids:['11','12'],cache_revision:'c'}]));
  assert.deepEqual(posts.map(p=>p.source_version),[undefined,'only-these-books',undefined]);
  assert.match(dialogs[2].messageHtml,/原来源缺少/);
});

test('manual and list decryption require the matching cache revision even after import',async()=>{
  const posts=[];
  const ctx=setup(sourceDetails+source('async function startDecrypt(','let polling=false,')+
    source("$('#btn-go').onclick=","$('#btn-local-delete').onclick=")+
    source("$('#btn-manual-go').onclick=",'// 卡片触摸反馈'),{
      selected:new Set(['42']),cacheRevision:'old',loadState(){},updateFloat(){},
      fetchJsonWithTimeout:async(u,o)=>{posts.push(JSON.parse(o.body));return {ok:true};},
      pollProgress(){},updateAllLocalSelections(){},
      document:{querySelector:()=>({click(){}})}
    });
  await ctx.$('#btn-go').onclick();
  ctx.cacheRevision='new';
  await ctx.startDecrypt(['42'],'old');
  ctx.$('#manual-input').value='12 42';
  await ctx.$('#btn-manual-go').onclick();
  ctx.cacheRevision='';
  await ctx.$('#btn-manual-go').onclick();
  assert.deepEqual(posts,[{ids:['42'],cache_revision:'old'},{ids:['12','42'],cache_revision:'new'}]);
});

test('a source used for refresh need not be a favourite',async()=>{
  const ctx=setup(source('let favSources=', 'function bindSrcActions('),{
    api:async()=>({saved:'/active',favourites:['/fav'],sources:[{path:'/active'},{path:'/fav'}]}),
    srcCard:(item,saved,fav)=>item.path+(item.path===saved?' current':'')+(fav?' favourite':'')+'\n',
    bindSrcActions(){},bindImport(){},importPathInputs:['#src-input']
  });
  await ctx.loadSources();
  assert.equal(ctx.$('#src-list').innerHTML,'/active current\n/fav favourite\n');
});

test('single downloads, inline anchors and ZIP preparation send the chosen file versions',async()=>{
  const urls=[];
  let post;
  const ctx=setup(output+
    source('function showExportReport(', "$('#btn-out-export').onclick=")+
    source('async function downloadSelectedOutputsToCurrentDevice()', "$('#btn-out-download').onclick=")+
    source('function sortOutputsForDisplay(', 'const outList='),{
      allOutputs:files(),outSel:new Set(['A.txt']),outFilter:'all',exportOptions:{images:false},
      nativeDownloadBridge:()=>null,document:{
        body:{appendChild(){},removeChild(){}},
        createElement:()=>({style:{},click(){urls.push(this.href);}})
      },
      api:async(url,opts)=>{
        post=JSON.parse(opts.body);
        return {ok:true,url:'/prepared',filename:post.names.length===1?'A.txt':'out.zip',optional_missing:post.options.images?['图片/A']:[]};
      },
      mkIcon(){},icon(){},fmtSize(){},fmtTime(){},updateOutFloat(){}
    });
  ctx.renderOut();
  assert.match(ctx.$('#out-list').innerHTML,/href="\/download\/A.txt\?version=a"/);
  await ctx.downloadSelectedOutputsToCurrentDevice();
  assert.deepEqual(urls,['/prepared']);
  assert.deepEqual(post.expected_versions,{'A.txt':'a'});
  assert.equal(ctx.outSel.size,0);
  ctx.outSel=new Set(['A.txt','B.epub']);ctx.exportOptions.images=true;
  await ctx.downloadSelectedOutputsToCurrentDevice();
  assert.deepEqual(post.expected_versions,{'A.txt':'a','B.epub':'b'});
  assert.deepEqual([...ctx.outSel],['A.txt']);
  assert.match(ctx.messages.at(-1),/附加项不完整/);
  assert.equal(ctx.$('#save-report').hidden,false);
  assert.match(ctx.$('#save-report-body').textContent,/图片\/A/);
});

const exportSettings=source('function clearSelectionForSettingsChange(', 'function renderFavDirs(')+
    source("$('#btn-save-dir').onclick=",'// APK 当前设备下载目录');
function settingsPage(overrides){
  return setup(output+exportSettings,{
    exportDir:'/old',exportAutoCleanup:false,exportDirVersion:0,exportCleanupVersion:0,
    uiRevision:1,exportFavVersion:0,exportCleanupSaving:false,outSel:new Set(['A.txt']),
    restoreAsyncInput(){},renderOut(){},syncExportCleanupUI(){},...overrides
  });
}
test('either changed export setting clears a selection and announces the change',async()=>{
  for(const changed of [{dir:'/new',auto_cleanup:false},{dir:'/old',auto_cleanup:true}]){
    const ctx=settingsPage({pollApi:async()=>changed});
    await ctx.loadExportDir();
    assert.equal(ctx.outSel.size,0);
    assert.match(ctx.messages.at(-1),/重新选择/);
    assert.equal(ctx.exportDir,changed.dir);
    assert.equal(ctx.exportAutoCleanup,changed.auto_cleanup);
  }
});
test('late export setting acknowledgements cannot replace a later value from another page',async()=>{
  let save,reads=0;
  const ctx=settingsPage({
    api:()=>new Promise(resolve=>{save=resolve;}),
    pollApi:async()=>{reads++;return {dir:'/new',auto_cleanup:false};}
  });
  const first=ctx.$('#export-auto-cleanup').onclick();
  await ctx.loadExportDir();save({ok:true,auto_cleanup:true});await first;
  assert.equal(ctx.exportAutoCleanup,false);
  ctx.$('#export-dir-input').value='/my-dir';
  const second=ctx.$('#btn-save-dir').onclick();
  await ctx.loadExportDir();save({ok:true,dir:'/my-dir'});await second;
  assert.equal(ctx.exportDir,'/new');
  assert.equal(ctx.$('#export-dir-input').value,'/my-dir');
  assert.equal(reads,4);
});

test('manual task refresh cannot consume the enqueue timeout and identical retries keep the original ID',async()=>{
  let now=10;
  const sent=[];
  const ctx=taskPage({
    Date:{now:()=>now},
    fetchJsonWithTimeout:async(u,o)=>{
      const body=JSON.parse(o.body);
      sent.push(body);
      if(sent.length===1)throw Error('lost');
      return {ok:true,request_id:body.request_id,task_id:'original',duplicate:true};
    },
    pollApi:async()=>({running:false,tasks:[],task_revision:100})
  });
  await ctx.onlineDownload('42','','Book',['1','2']);
  await new Promise(resolve=>setImmediate(resolve));
  for(let i=0;i<18;i++)await ctx.onlinePoll();
  await ctx.onlineDownload('42','','Book',['1','2']);
  assert.equal(sent.length,1);
  assert.equal(ctx.onlineTaskRevision,100);
  now+=30000;
  await ctx.onlinePoll();
  await ctx.onlineDownload('42','','Book',['2','1']);
  await ctx.onlineDownload('42','','Book',['1']);
  assert.equal(sent[1].request_id,sent[0].request_id);
  assert.notEqual(sent[2].request_id,sent[0].request_id);
});

test('new task revisions refresh short, failed or cleared tasks even when both queues are idle',async()=>{
  const updates=[];
  const revision={revision:1,online_task_revision:1,local_task_revision:1,online_running:false,local_running:false};
  const ctx=setup(source('let uiRevision=null','async function loadOutputsFromLegacyState(')+
    'uiRevision=1;loadExportDir.revision=1;onlineTaskRevision=1;localTaskRevision=1;',{
      _onlineStatusRequestId:0,authActionBusy:false,loginRevision:'A',
      loginStatusBusy:false,loginRetryAt:0,polling:false,onPolling:false,
      pollApi:async()=>revision,loadExportDir(){},
      onlinePoll:()=>updates.push('online'),pollProgress:()=>updates.push('local')
    });
  await ctx.checkUiRevision();
  assert.deepEqual(updates,[]);
  revision.online_task_revision++;
  await ctx.checkUiRevision();
  vm.runInContext('onlineTaskRevision=2;',ctx);
  revision.local_task_revision++;
  await ctx.checkUiRevision();
  assert.deepEqual(updates,['online','local']);
});

test('LAN settings hide all three APK-only update controls',()=>{
  const ctx=setup(source('  var info=nativeInfo();','  /* 打开 / 关闭 */'),{nativeInfo:()=>null,swAuto:{parentNode:{style:{}}},frAuto:{parentNode:{style:{}}}});
  for(const button of [ctx.swAuto,ctx.frAuto,ctx.$('#settings-check')]){
    assert.equal(button.disabled,true);
    assert.equal(button.parentNode.style.display,'none');
  }
});


const loginFields=source('function authPayload(data)', 'const TRANSPORT_STORAGE_KEY=');
const passwordHandlers=source('async function submitAccountAuth(', '// ===== 独立手机号短信登录');
const smsHandlers=source('let phoneSmsPending=', "document.getElementById('phone-area').addEventListener('change',invalidatePhoneSms);");
function loginPage(overrides){
  const ctx=setup(requestIds+loginFields+passwordHandlers+smsHandlers,{
    loginRevision:'initial',selectedDeviceContext:()=>({device_mode:'compat'}),
    authFailureText:e=>e.message,_ver:()=> '2.9.366',setInterval:()=>77,clearInterval(){},
    ...overrides
  });
  ctx.$('#on-ver').value='2.9.366';
  ctx.$('#pwd-name').value='first';
  ctx.$('#pwd-pass').value='test input';
  ctx.$('#phone-sms-consent').checked=true;
  ctx.$('#code-name').value='12345678';
  Object.assign(ctx.$('#phone-area'),{value:'2',selectedIndex:0,options:[{dataset:{code:'852'}}]});
  return ctx;
}
test('password, resend and phone verification retain the initial login revision and abort on account changes',async()=>{
  for(const action of ['#btn-pwd-login','#btn-pwd-resend','#btn-send-code','#btn-code-login']){
    for(const change of [false,true]){
      const calls=[];
      const ctx=loginPage({
        authApi:async(url,opts)=>{
          calls.push([url,JSON.parse(opts.body)]);
          if(calls.length===1)return {need_geetest:true,sms_session_id:'sms',geetest:{session_id:'challenge'}};
          return {ok:true,code_sent:true,sms_session_id:'sms'};
        },
        requestHumanVerification:async()=>{
          if(change)ctx.loginRevision='replaced';
          return {session_id:'challenge'};
        },
        _afterLogin(){},loginFailed(){}
      });
      if(action==='#btn-code-login'){
        ctx.$('#code-val').value='1234';
        vm.runInContext("phoneSmsPending={id:'sms',key:phoneSmsContext().key}",ctx);
      }
      await ctx.$(action).onclick();
      assert.equal(calls.length,change?1:2,action);
      assert.ok(calls.every(([,body])=>body.login_revision==='initial'));
      if(!change){
        assert.equal(calls[1][1].geetest.session_id,'challenge');
        if(action==='#btn-pwd-resend')assert.equal(calls[1][0],'/api/online/password_login');
      }
    }
  }
});
test('password and reset code state cannot outlive edits to the account or verification configuration',async()=>{
  let respond;
  const ctx=loginPage({authApi:()=>new Promise(resolve=>{respond=resolve;})});
  const pwd=ctx.$('#pwd-name'),row=ctx.$('#pwd-code-row');
  const request=ctx.$('#btn-pwd-login').onclick();
  pwd.value='second';pwd.events.input();
  respond({need_code:true,code_sent:true});await request;
  assert.equal(row.style.display,'none');
  const resend=ctx.$('#btn-pwd-resend');
  const again=resend.onclick();respond({ok:true});await again;
  assert.equal(resend.disabled,true);
  pwd.events.input();assert.equal(resend.disabled,true);
  pwd.value='third';pwd.events.input();assert.equal(resend.disabled,false);
  pwd.value='second';pwd.events.input();assert.equal(resend.disabled,true);
  ctx.$('#reset-name').value='reset-1';
  const reset=ctx.$('#btn-reset-code');
  const sending=reset.onclick();ctx.$('#reset-name').value='reset-2';
  ctx.$('#reset-name').events.input();respond({ok:true});await sending;
  assert.equal(reset.disabled,false);
  ctx.$('#reset-code').value='1234';ctx.$('#pwd-code').value='4567';
  ctx.invalidateVerificationInputs();
  assert.equal(ctx.$('#reset-code').value,'');
  assert.equal(ctx.$('#pwd-code').value,'');
});
test('reset phone formatting keeps the same cooldown and code while a different number clears both',async()=>{
  for(const [typed,equivalent] of [['2-123 456','2-123456'],['+86 138 0000 0000','13800000000']]){
    const sent=[];
    const ctx=loginPage({authApi:async(url,o)=>{sent.push(JSON.parse(o.body).login_name);return {ok:true};}});
    ctx.resetPanel(true);
    const name=ctx.$('#reset-name'),button=ctx.$('#btn-reset-code'),code=ctx.$('#reset-code');
    name.value=typed;name.events.input();await button.onclick();
    code.value='1234';name.value=equivalent;name.events.input();
    assert.equal(code.value,'1234');assert.equal(button.disabled,true);
    await button.onclick();assert.equal(sent.length,1);
    name.value='2-123457';name.events.input();
    assert.equal(code.value,'');assert.equal(button.disabled,false);
  }
});
test('unknown password-change outcome and failed auto-login both reconcile without resubmitting',async()=>{
  for(const result of [{ok:false,change_uncertain:true},{ok:true,password_changed:true,auto_login:false}]){
    let posts=0,rechecks=0,body;
    const ctx=loginPage({
      authApi:async(url,o)=>{posts++;body=JSON.parse(o.body);return result;},
      onStatus:async()=>{rechecks++;},
      loginFailed:undefined
    });
    vm.runInContext(source('async function loginFailed(', 'let _pendingGeetest='),ctx);
    ctx.$('#reset-name').value='first';
    ctx.$('#reset-code').value='1234';
    ctx.$('#reset-pass').value=ctx.$('#reset-pass-confirm').value='new input';
    await ctx.$('#btn-reset-submit').onclick();
    assert.equal(posts,1);assert.equal(rechecks,1);
    assert.equal(body.login_revision,'initial');
    assert.equal(ctx.$('#reset-pass').value,'');
    assert.match(ctx.messages.at(-1),result.change_uncertain?/未确认/:/自动登录失败/);
    assert.doesNotMatch(ctx.messages.join(' '),/密码修改失败/);
  }
});
test('verified SMS recovery requires explicit restart and a fresh challenge for the same phone',async()=>{
  for(const action of ['cancel','changed','cooldown','confirm']){
    const posts=[];
    let confirmations=0;
    const ctx=loginPage({
      confirmDialog:async()=>{
        confirmations++;
        if(action==='changed')ctx.$('#code-name').value='55555555';
        return action!=='cancel';
      },
      authApi:async(url,o)=>{
        posts.push(JSON.parse(o.body));
        if(posts.length===1)return {ok:false,activation_pending:true,retry_after_seconds:action==='cooldown'?5:0};
        if(posts.length===2)return {ok:false,sms_session_id:'fresh',need_geetest:true,geetest:{session_id:'challenge'}};
        return {ok:true,code_sent:true,sms_session_id:'fresh'};
      },
      requestHumanVerification:async()=>({session_id:'challenge'})
    });
    await ctx.$('#btn-send-code').onclick();
    assert.equal(confirmations,action==='cooldown'?0:1);
    assert.equal(posts.length,action==='confirm'?3:1);
    assert.equal(posts[0].restart_sms,undefined);
    if(action==='confirm'){
      assert.equal(posts[1].restart_sms,true);
      assert.equal(posts[1].sms_session_id,undefined);
      assert.equal(posts[1].geetest,undefined);
      assert.equal(posts[2].restart_sms,undefined);
      assert.equal(posts[2].geetest.session_id,'challenge');
      assert.equal(posts[2].sms_session_id,'fresh');
      assert.equal(posts[2].login_revision,'initial');
    }
  }
});
test('after login status goes offline, the next foreground event retries even with an empty login revision',async()=>{
  let calls=0;
  const code=source('let uiRevision=null','async function loadOutputsFromLegacyState(')+
    source('let _onlineStatusRequestId=','function invalidateLoginView(')+
    source('async function onStatus(', "$('#btn-auth-retry')")+
    source('function syncPageActivity()', "document.addEventListener('visibilitychange',syncPageActivity);")+
    'uiRevision=1;loadExportDir.revision=1;';
  const ctx=setup(code,{
    loadExportDir(){},onPolling:false,polling:false,
    _showOnlineAuthChecking(){},_showOnlineAuthStatusFailure(){},_hideOnlineAuthStatus(){},_resetOnlineAuthVisualState(){},
    dismissLoginVerification(){},invalidatePhoneSms(){},invalidatePasswordCode(){},invalidateResetCode(){},
    authFailureText:e=>e.message,pendingDownloads:new Map(),unconfirmedDownloads:new Map(),_chapModalBid:null,clearShelf(){},
    resumePausedPolls(){},
    authApi:async()=>{if(++calls===1)throw Error('offline');return {logged_in:false,login_revision:'B'};},
    pollApi:async()=>({revision:1,login_revision:'B'})
  });
  ctx.document.documentElement={classList:{toggle(){}}};
  await ctx.onStatus();
  await ctx.checkUiRevision();
  assert.equal(calls,1);
  ctx.syncPageActivity();await new Promise(r=>setImmediate(r));
  assert.equal(calls,2);
  assert.equal(vm.runInContext('loginRevision',ctx),'B');
  ctx.syncPageActivity();await new Promise(r=>setImmediate(r));
  assert.equal(calls,2);
});


test('if the source changes while planning deletion there is no stale confirmation',async()=>{
  let reply;
  const dialogs=[],requests=[];
  const ctx=setup(sourceDetails+source("$('#btn-local-delete').onclick=", "$('#btn-manual-go').onclick="),{
    cacheRevision:'batch1',cacheSourcePaths:{database:'D',books:'B',keys:'K'},cacheSourceDelete:true,cacheSourceIds:new Set(['11']),
    selected:new Set(['11']),stateRequestId:0,applyLocalLists(){},
    postJson:()=>new Promise(resolve=>{reply=resolve;}),
    confirmDialog:async opts=>{dialogs.push(opts);return true;},
    api:async(url,opts)=>{requests.push(JSON.parse(opts.body));return {ok:true,deleted:['11']};}
  });
  const remove=ctx.$('#btn-local-delete').onclick;
  const waiting=remove();
  ctx.cacheRevision='batch2';reply({ok:true,source_version:'stale'});await waiting;
  assert.equal(dialogs.length,0);assert.equal(requests.length,0);
  const retry=remove();
  reply({ok:false,error:'not readable'});await retry;
  assert.equal(dialogs[0].offerLocal,false);
  assert.deepEqual(requests,[{ids:['11'],cache_revision:'batch2',local_only:true}]);
});

test('cache deletion never offers a new path or an unreported one',async()=>{
  const paths={database:'/B/db',books:'/B/books',keys:'/B/keys'};
  for(const resolved of [null,{...paths,books:'/C/books'}]){
    const ctx=setup(sourceDetails+source("$('#btn-local-delete').onclick=", "$('#btn-manual-go').onclick="),{
      selected:new Set(['11']),cacheSourceIds:new Set(['11']),cacheRevision:'batch',
      cacheSourceDelete:true,cacheSourcePaths:paths,
      postJson:async()=>({ok:true,source_version:'v',resolved}),
      confirmDialog:async opts=>{ctx.opts=opts;return false;}
    });
    await ctx.$('#btn-local-delete').onclick();
    assert.equal(ctx.opts.offerLocal,false);
    assert.match(ctx.opts.messageHtml,/仅删除内部副本/);
  }
});

test('an active source edit disables import until it is dismissed',async()=>{
  const edit={dataset:{editsrc:'/A'},closest:()=>card};
  const importBtn={dataset:{path:'/A',resolved:JSON.stringify(plannedPaths)},closest:()=>card};
  const box={querySelectorAll:key=>({'[data-editsrc]':[edit],'.act-import':[importBtn]})[key]||[]};
  const input={value:'/A',focus(){},setSelectionRange(){}};
  const cancel={},save={};
  const name={querySelector:key=>({'.edit-inp':input,'.ed-ok':save,'.ed-cancel':cancel})[key]};
  const card={querySelector:key=>({'.name':name,'.act-import':importBtn})[key]};
  const posts=[];
  const ctx=setup(sourceDetails+source('function bindSrcActions(',"$('#btn-add-src').onclick=")+
    source('function bindImport(', "$('#btn-probe').onclick="),{
    loadSources(){},
    api:async(u,o)=>{posts.push(JSON.parse(o.body));return {ok:false};}
  });
  ctx.bindSrcActions(box);ctx.bindImport(box);
  edit.onclick();input.value='/B';
  assert.equal(importBtn.disabled,true);
  await importBtn.onclick();assert.equal(posts.length,0);
  cancel.onclick();assert.equal(importBtn.disabled,false);
  await importBtn.onclick();assert.deepEqual(posts,[{path:'/A',expected_resolved:plannedPaths}]);
});

test('a lost whole-book receipt survives switching between shelf and manual entry',async()=>{
  let now=5;
  const sent=[];
  const ctx=taskPage({
    Date:{now:()=>now},
    fetchJsonWithTimeout:async (url,o)=>{
      const body=JSON.parse(o.body);sent.push(body);
      if(sent.length===1)throw Error('offline');
      return {ok:true,request_id:body.request_id,task_id:'existing',duplicate:true};
    },
    pollApi:async()=>({running:false,tasks:[]})
  });
  await ctx.onlineDownload('42','','Old title');
  now+=31000;await ctx.onlinePoll();
  await ctx.onlineDownload('42');
  assert.equal(sent[0].request_id,sent[1].request_id);
  await ctx.onlineDownload('42');
  assert.notEqual(sent[0].request_id,sent[2].request_id);
});

test('lost SMS replies are looked up without resending the message, including before login',async()=>{
  for(const late of [false,true]){
    const calls=[];
    let reads=0;
    const ctx=loginPage({
      authApi:async(url,o)=>{
        const data=JSON.parse(o.body);calls.push([url.split('/').at(-1),data]);
        if(url.endsWith('/send_code'))throw new TypeError('offline');
        if(url.endsWith('/send_status')){
          if(++reads===1&&late)return {ok:false,error:'not yet'};
          return {ok:true,code_sent:true,sms_session_id:'original',retry_after_seconds:10};
        }
        return {ok:true};
      },_afterLogin(){}
    });
    await ctx.$('#btn-send-code').onclick();
    if(late)assert.equal(ctx.$('#btn-send-code').textContent,'查询发送结果');
    ctx.$('#code-val').value='1234';
    await ctx.$('#btn-code-login').onclick();
    assert.deepEqual(calls.map(([action])=>action),late?
      ['send_code','send_status','send_status','login']:['send_code','send_status','login']);
    const id=calls[0][1].sms_request_id;
    assert.ok(id);
    for(const [,data] of calls.slice(1,-1)){
      assert.equal(data.sms_request_id,id);
      assert.equal(data.ver_code,undefined);assert.equal(data.geetest,undefined);
    }
    assert.equal(calls.at(-1)[1].sms_session_id,'original');
  }
});

test('lost SMS lookup cannot activate a different phone or automatically resend',async()=>{
  const calls=[];
  const ctx=loginPage({
    authApi:async url=>{calls.push(url);throw new TypeError('offline');},
    confirmDialog:async()=>false
  });
  await ctx.$('#btn-send-code').onclick();
  await ctx.$('#btn-send-code').onclick();
  assert.equal(calls.filter(url=>url.endsWith('send_code')).length,1);
  ctx.$('#code-name').value='00001111';ctx.invalidatePhoneSms();
  ctx.$('#code-val').value='4321';
  await ctx.$('#btn-code-login').onclick();
  assert.equal(calls.filter(url=>url.endsWith('send_status')).length,2);
  assert.equal(calls.filter(url=>url.endsWith('login')).length,0);
});

test('incomplete SMS receipts and lookups only recover a usable session for the original request',async()=>{
  for(const bad of [
    {ok:true},
    {ok:true,code_sent:true,sms_session_id:' '},
    {ok:true,code_sent:'false',sms_session_id:'wrong'},
    {ok:false,code_sent:true,sms_session_id:'wrong'},
    {ok:true,code_sent:true,send_uncertain:true,sms_session_id:'wrong'}
  ]){
    const calls=[];
    const ctx=loginPage({
      authApi:async(url,options)=>{
        calls.push([url.split('/').at(-1),JSON.parse(options.body)]);
        if(calls.length<=2)return bad;
        if(url.endsWith('/send_status'))return {ok:false,send_uncertain:true,code_sent:false,sms_session_id:'received'};
        return {ok:false};
      },_afterLogin(){}
    });
    await ctx.$('#btn-send-code').onclick();
    assert.equal(ctx.$('#btn-send-code').textContent,'查询发送结果');
    assert.doesNotMatch(ctx.messages.join(' '),/已发送/);
    ctx.$('#code-val').value='1234';
    await ctx.$('#btn-code-login').onclick();
    assert.deepEqual(calls.map(([action])=>action),['send_code','send_status','send_status','login']);
    for(const [,body] of calls.slice(1,3)){
      assert.equal(body.sms_request_id,calls[0][1].sms_request_id);
      assert.equal(body.ver_code,undefined);
    }
    assert.equal(calls[3][1].sms_session_id,'received');
  }
});

test('only stale verification dialogs are dismissed, without cancelling a download',async()=>{
  const shown=[],dismissed=[],posted=[];
  const ctx=setup(verification+source('function invalidateLoginView(', 'function showWallet('),{
    loginRevision:'A',_onlineStatusRequestId:0,clearShelf(){},_chapModalBid:null,
    invalidatePhoneSms(){},invalidatePasswordCode(){},invalidateResetCode(){},
    window:{CwmAndroid:{
      showGeetest:raw=>shown.push(JSON.parse(raw).session_id),
      dismissGeetest:id=>dismissed.push(id)
    }},
    authApi:async(url,opts)=>{posted.push(JSON.parse(opts.body));return {ok:true};}
  });
  const old=ctx.requestHumanVerification({session_id:'old'});
  ctx.invalidateLoginView();
  await assert.rejects(old,e=>e.stale===true);
  const next=ctx.handleDownloadVerification([verifyTask]);
  ctx.window.cwmGeetestResult({ok:false,session_id:'old'});
  ctx.dismissLoginVerification();
  assert.deepEqual(shown,['old','s']);
  assert.deepEqual(dismissed,['old']);
  await ctx.handleDownloadVerification([]);await next;
  assert.deepEqual(dismissed,['old','s']);
  assert.deepEqual(posted,[]);
});

test('manual errors with no matching card remain visible after the queue stops',()=>{
  const ctx=setup(source('function progHTML(', 'function updateLocalProgress('),{
    localBooks:[{id:'1'}],progressCache:{
      1:{status:'done',message:'matched task'},
      2:{status:'error',message:'failure reason'}
    }
  });
  ctx.renderOtherLocalTasks();
  const box=ctx.$('#local-unmatched');
  assert.match(box.innerHTML,/手动书号 2/);assert.match(box.innerHTML,/failure reason/);
  assert.doesNotMatch(box.innerHTML,/matched task/);
  ctx.progressCache={};ctx.renderOtherLocalTasks();assert.equal(box.innerHTML,'');
});

test('rejected browser preparation preserves the selected file and reports the conflict',async()=>{
  const ctx=setup(output+source('async function downloadSelectedOutputsToCurrentDevice()', "$('#btn-out-download').onclick="),{
    allOutputs:files(),outSel:new Set(['A.txt']),exportOptions:{},nativeDownloadBridge:()=>null,
    mkIcon(){},api:async()=>({ok:false,error:'generation running'})
  });
  await ctx.downloadSelectedOutputsToCurrentDevice();
  assert.deepEqual([...ctx.outSel],['A.txt']);
  assert.match(ctx.messages.at(-1),/generation running/);
  assert.equal(ctx.$('#btn-out-download').disabled,false);
});

test('rejecting submission preserves the chapter selection and a late success leaves new edits open',async()=>{
  let accept,closed=0,ids=['11','12'];
  const ctx=setup(source('function checkedChapterIds(', 'const _outputsSyncedForDoneTasks='),{
    _chapModalBid:'1',_chapSeq:6,loginRevision:'A',_chapModalName:'A',_chapSelectionData:{login_revision:'A'},
    closeChapModal:()=>closed++,onlineDownload:(bid,c,name,chapters,callback)=>{accept=callback;}
  });
  ctx.$('#chap-list').querySelectorAll=()=>ids.map(chapterId=>({dataset:{chapterId}}));
  const button=ctx.$('#chap-modal-ok');
  await button.onclick();assert.equal(closed,0);assert.equal(button.disabled,false);
  ids.pop();accept();assert.equal(closed,0);
  await button.onclick();accept();assert.equal(closed,1);
});


test('denied storage falls back to page memory and theme initialization continues',()=>{
  const code='Object.defineProperty(globalThis,"localStorage",{get(){throw Error("denied");}});'+
    source('function initTheme()', 'function fmtTime(')+'\ninitTheme();';
  const ctx=setup(code,{document:{getElementById(){},addEventListener(){}},window:{addEventListener(){}}});
  vm.runInContext("cwmStorage.setItem('theme','dark')",ctx);
  assert.equal(vm.runInContext("cwmStorage.getItem('theme')",ctx),'dark');
  vm.runInContext("cwmStorage.removeItem('theme')",ctx);
  assert.equal(vm.runInContext("cwmStorage.getItem('theme')",ctx),null);
});

test('slow state and settings reads leave login and task polling independent',async()=>{
  const snapshot={revision:2,login_revision:'A',online_task_revision:1};
  let resolveState,resolveSettings,taskReads=0,loginReads=0,stateReads=0,settingReads=0;
  const ctx=setup(source('let uiRevision=null','async function loadOutputsFromLegacyState(')+
      'uiRevision=1;onlineTaskRevision=1;loadExportDir.revision=1;',{
    _onlineStatusRequestId:0,authActionBusy:false,loginRevision:'A',selected:new Set(),
    loginStatusBusy:false,loginRetryAt:0,polling:false,onPolling:false,
    pollApi:async()=>snapshot,
    authApi:()=>new Promise(resolve=>{resolveState=resolve;stateReads++;}),
    loadExportDir:()=>new Promise(resolve=>{resolveSettings=resolve;settingReads++;}),
    onStatus(){loginReads++;},invalidateLoginView(){ctx.loginRevision='';},onlinePoll(){taskReads++;}
  });
  await ctx.checkUiRevision();
  snapshot.login_revision='B';snapshot.online_task_revision++;
  await ctx.checkUiRevision();
  assert.equal(loginReads,1);assert.equal(taskReads,1);
  assert.equal(stateReads,1);assert.equal(settingReads,1);
  resolveState(null);resolveSettings(false);
});

test('clearing download history survives reload and does not suppress a later task for the same book',()=>{
  const values=new Map();
  const storage={
    getItem:key=>values.get(key),setItem:(key,value)=>values.set(key,value),removeItem:key=>values.delete(key)
  };
  const page=()=>setup(source('function _downloadTaskKey(', 'async function syncCompletedOutputs(')+
    source('const _loggedTaskKeys=', 'function formatResultText('),{localStorage:storage,renderDlLog(){}});
  let ctx=page();
  const done=Array.from({length:31},(_,i)=>({task_id:'task'+i,book_id:'1',message:'ok'}));
  done.forEach(task=>ctx.logTaskOnce(task));
  ctx.clearDownloadLog(JSON.parse(values.get('cwm-dllog')));
  ctx=page();done.forEach(task=>ctx.logTaskOnce(task));
  assert.equal(values.has('cwm-dllog'),false);
  ctx.logTaskOnce({...done[0],task_id:'later'});
  assert.deepEqual(JSON.parse(values.get('cwm-dllog')).map(entry=>entry.key),['later']);
});

test('export favourites refresh from the saved list even if an older acknowledgement arrives last',async()=>{
  let first;
  const ctx=settingsPage({
    api:()=>new Promise(resolve=>{first=resolve;}),
    pollApi:async()=>({auto_cleanup:false,dir:'/old',suggestions:['/A','/B']}),
    renderFavDirs:dirs=>{ctx.last=[...dirs];}
  });
  vm.runInContext(source('async function refreshFavouriteDirs()', "$('#btn-save-dir').onclick="),ctx);
  ctx.$('#export-dir-input').value='/A';
  const earlier=ctx.$('#btn-add-fav').onclick();
  ctx.$('#export-dir-input').value='/B';
  ctx.api=async()=>({ok:true,dirs:['/A','/B']});
  await ctx.$('#btn-add-fav').onclick();
  first({ok:true,dirs:['/A']});await earlier;
  assert.deepEqual(ctx.last,['/A','/B']);
});

test('a previous SAF reply does not uncheck the same file selected again while saving',async()=>{
  let id;
  const ctx=setup(output+reportOutput+requestIds+source('let nativeDownload=null;', 'function nativeDownloadBridge(')+
    source('window.cwmNativeDownloadResult=', 'const nativeDirButton=')+
    source('async function downloadSelectedOutputsToCurrentDevice()', "$('#btn-out-download').onclick="),{
      outSel:new Set(),allOutputs:files(),exportOptions:{},mkIcon(){},renderOut(){},loadNativeDownloadDirectory(){},
      nativeDownloadBridge:()=>({downloadOutputs:(names,opts)=>{id=JSON.parse(opts).request_id;}})
    });
  ctx.setOutputSelected('A.txt',true);ctx.setOutputSelected('B.epub',true);
  await ctx.downloadSelectedOutputsToCurrentDevice();
  ctx.setOutputSelected('A.txt',false);ctx.setOutputSelected('A.txt',true);
  ctx.window.cwmNativeDownloadResult({batch:true,request_id:id,type:'completed',clear_selection:true});
  assert.deepEqual([...ctx.outSel],['A.txt']);
});

test('the release checker requires an uploaded nonempty APK and a download URL',()=>{
  const {hasInstallPackage}=setup(source('  function hasInstallPackage(', '  function check(manual){'));
  const ready={state:'uploaded',name:'test.apk',size:42,browser_download_url:'https://example.invalid/new.apk'};
  for(const assets of [[],undefined,[{...ready,name:'test.zip'}],[{...ready,size:0}],
      [{...ready,state:'starter'}],[{...ready,browser_download_url:''}]]){
    assert.equal(hasInstallPackage({assets}),false);
  }
  assert.equal(hasInstallPackage({assets:[ready]}),true);
});

test('late password-reset result does not clear a second form or its resend timer',async()=>{
  for(const result of [{ok:true,password_changed:true,auto_login:false},{ok:false,change_uncertain:true}]){
    let release;
    const ctx=loginPage({
      authApi:async url=>url.endsWith('/modify')?new Promise(resolve=>{release=resolve;}):{ok:true},
      onStatus:async()=>{}
    });
    vm.runInContext(source('async function loginFailed(', 'let _pendingGeetest='),ctx);
    ctx.resetPanel(true);ctx.$('#reset-name').value='first';
    ctx.$('#reset-code').value='1234';ctx.$('#reset-pass').value=ctx.$('#reset-pass-confirm').value='test password';
    const request=ctx.$('#btn-reset-submit').onclick();
    ctx.resetPanel(false);ctx.$('#pwd-name').value='second';ctx.resetPanel(true);
    await ctx.$('#btn-reset-code').onclick();ctx.$('#reset-code').value='4321';
    release(result);await request;
    assert.equal(ctx.$('#password-reset-panel').hidden,false);
    assert.equal(ctx.$('#reset-code').value,'4321');
    assert.equal(ctx.$('#btn-reset-code')._resendTimer,77);
    assert.match(ctx.messages.at(-1),/上一次.*(自动登录失败|未确认)/);
  }
});

test('a late task receipt after the retry window acknowledges the original selection once',async()=>{
  let now=100,sent,accepted=0,feedback='';
  const ctx=taskPage({
    Date:{now:()=>now},
    fetchJsonWithTimeout:async(url,options)=>{sent=JSON.parse(options.body);throw Error('offline');},
    pollApi:async()=>({tasks:[],running:false})
  });
  await ctx.onlineDownload('1','','Book',['11'],()=>accepted++,message=>{feedback=message;});
  now+=16000;await ctx.onlinePoll();assert.match(feedback,/手动重试/);
  const receipt={book_id:'1',request_id:sent.request_id,task_id:'T',status:'done'};
  ctx.reconcileDownloads([{...receipt,book_id:'2'}],[]);assert.equal(accepted,0);
  ctx.reconcileDownloads([receipt],[]);ctx.reconcileDownloads([receipt],[]);
  assert.equal(accepted,1);assert.equal(vm.runInContext('unconfirmedDownloads.size',ctx),0);
  assert.match(ctx.messages.at(-1),/原下载任务/);
});

test('slow or failed output refresh cannot delay task verification, and failed reads retry independently',async()=>{
  const timers=[],queries=[],prompts=[];
  let release,reads=0;
  const done={status:'done',task_id:'first',book_id:'1'};
  const ctx=taskPage({
    logTaskOnce:()=>false,
    pollApi:async url=>{
      queries.push(url);
      return {tasks:[done,{book_id:'2',status:queries.length===1?'running':'verification'}],running:true};
    },
    handleDownloadVerification:tasks=>prompts.push(tasks[1].status),
    setTimeout:(fn,ms)=>{timers.push([fn,ms]);return timers.length;},
    loadOutputsFromLegacyState:async()=>{
      if(++reads===1)await new Promise((_,reject)=>{release=reject;});
    }
  });
  await ctx.onlinePoll();await ctx.onlinePoll();await ctx.onlinePoll();
  assert.equal(queries.length,3);assert.equal(reads,1);assert.equal(prompts[1],'verification');
  release(Error('offline'));await new Promise(r=>setImmediate(r));
  timers.find(([,ms])=>ms===3000)[0]();await new Promise(r=>setImmediate(r));
  await ctx.onlinePoll();
  assert.equal(reads,2);assert.ok(ctx._outputsSyncedForDoneTasks.has('first'));
});

test('chapter picker moves focus, reports rejection inside the dialog and restores focus when closed',async()=>{
  let focused;
  const ctx=setup(source('function openChapModal(', 'async function loadChapterTree(')+
    source('function checkedChapterIds(', 'const _outputsSyncedForDoneTasks='),{
      _chapModalBid:null,_chapModalName:'',_chapSelectionData:null,_chapSeq:1,loginRevision:'L',
      loadChapterTree(){},onlineDownload:async(b,c,n,ids,accepted,report)=>{report('queue busy');}
    });
  const modal=ctx.$('#chap-modal'),trigger={focus(){focused='trigger';},isConnected:true};
  modal.contains=()=>false;modal.removeAttribute=()=>{};
  modal.classList={contains:()=>true,add(){},remove(){}};
  ctx.$('#chap-modal-title').focus=()=>{focused='title';};
  ctx.$('#chap-list').querySelectorAll=()=>[{dataset:{chapterId:'11'}}];
  ctx.openChapModal('1','Book',trigger);
  assert.equal(modal['aria-hidden'],'false');assert.equal(focused,'title');
  ctx._chapSelectionData={login_revision:'L'};
  await ctx.$('#chap-modal-ok').onclick();
  assert.equal(ctx.$('#chap-feedback').textContent,'queue busy');
  assert.equal(modal.hidden,false);assert.equal(ctx.$('#chap-modal-ok').disabled,false);
  ctx.closeChapModal();
  assert.equal(modal['aria-hidden'],'true');assert.equal(modal.inert,true);assert.equal(focused,'trigger');
});

test('reloading more than 30 completed tasks preserves the timestamps of all retained entries',()=>{
  const tasks=Array.from({length:31},(_,id)=>({task_id:'T'+id,book_id:String(id),message:'ok'}));
  const previous=tasks.slice(-30).reverse().map((t,i)=>({key:t.task_id,t:100000-i,bid:t.book_id,msg:t.message}));
  let rows=JSON.stringify(previous);
  const ctx=setup(source('function _downloadTaskKey(', 'async function syncCompletedOutputs(')+
    source('const _loggedTaskKeys=', 'function formatResultText('),{
      localStorage:{getItem:k=>k==='cwm-dllog'?rows:null,setItem:(k,v)=>{rows=v;}}
    });
  ctx.logTaskOnce(tasks);assert.deepEqual(JSON.parse(rows),previous);
  ctx.logTaskOnce([...tasks,{task_id:'new',book_id:'1'}]);
  const after=JSON.parse(rows);assert.equal(after.length,30);assert.equal(after[0].key,'new');
  assert.deepEqual(after.slice(1),previous.slice(0,29));
});

test('the workflow APK name has to match the newer release version',()=>{
  const {hasInstallPackage}=setup(source('  function hasInstallPackage(', '  function check(manual){'));
  const asset=version=>({name:'CwmSync-'+version+'-arm64-v8a.apk',size:123,state:'uploaded',
     browser_download_url:'https://example.invalid/artifact.apk'});
  const release={tag_name:'v2.1.7',assets:[asset('2.1.7')]};
  assert.equal(hasInstallPackage(release,true,['armeabi-v7a']),false);
  assert.equal(hasInstallPackage(release,true,['arm64-v8a','armeabi-v7a']),true);
  release.assets.push({...asset('2.1.7'),name:'CwmSync-2.1.7-universal.apk'});
  assert.equal(hasInstallPackage(release,true,['armeabi-v7a']),true);
  assert.equal(hasInstallPackage({tag_name:'v2.1.7',assets:[asset('2.1.6')]}),false);
  assert.equal(hasInstallPackage({tag_name:'v2.1.7',assets:[asset('2.1.6'),asset('2.1.7')]}),true);
  assert.equal(hasInstallPackage({tag_name:'v2.1.7',assets:[{...asset('2.1.7'),name:'CwmSync-2.1.6-universal.apk'}]}),false);
});

const deletion=sourceDetails+source("$('#btn-local-delete').onclick=", "$('#btn-manual-go').onclick=");
const plannedPaths={database:'/sample/db',books:'/sample/booksnew',keys:'/sample/keys'};
const planResult={ok:true,resolved:plannedPaths,source_version:'confirmed',source_encrypted_chapters:6,source_keys:5};

test('cache preflight expires on navigation, a later confirmation, or reselecting the same book',async()=>{
  for(const change of ['pageRevision+=2','dialogRevision++','setLocalSelected("11",false);setLocalSelected("11",true)']){
    for(const plan of [planResult,{ok:false,error:'unavailable'}]){
      let release,dialogs=0;
      const ctx=setup(deletion,{
        cacheRevision:'A',cacheSourceDelete:true,cacheSourceIds:new Set(['11']),cacheSourcePaths:plannedPaths,
        selected:new Set(['11']),postJson:()=>new Promise(resolve=>{release=resolve;}),
        confirmDialog(){dialogs++;return false;}
      });
      const pending=ctx.$('#btn-local-delete').onclick();
      vm.runInContext(change,ctx);release(plan);await pending;
      assert.equal(dialogs,0,change);assert.equal(ctx.$('#btn-local-delete').disabled,false);
    }
  }
});

test('confirmation keeps the active dialog, defaults to cancel, and cannot switch the original action',async()=>{
  let focused;
  const ctx=setup(source('let _confirmState=null;', '// 长时间复制'),{
    dialogRevision:0,document:{addEventListener(){},removeEventListener(){}},setTimeout:fn=>fn()
  });
  const classes={toggle(){},add(){},remove(){},contains(){return false;}};
  for(const key of ['mask','ok','msg','cancel','local']){
    const el=ctx.$('#cfm-'+key);
    el.classList=el.parentNode.classList=classes;el.focus=()=>{focused=key;};
  }
  const first=ctx.confirmDialog({title:'文件',okText:'删除'});
  assert.equal(await ctx.confirmDialog({title:'缓存',okText:'内部副本'}),false);
  assert.equal(ctx.$('#cfm-title').textContent,'文件');assert.equal(focused,'cancel');
  ctx.$('#cfm-ok').onclick();assert.equal(await first,true);
});

test('deletion displays distinct counts for both locations and requires a complete source preflight',async()=>{
  for(const count of [undefined,-1,6]){
    let dialog,body;
    const ctx=setup(deletion,{
      cacheRevision:'A',cacheSourceDelete:true,cacheSourceIds:new Set(['11']),cacheSourcePaths:plannedPaths,
      localBooks:[{id:11,chapters_cached:4}],selected:new Set(['11']),stateRequestId:0,
      postJson:async()=>({...planResult,source_encrypted_chapters:count}),
      confirmDialog:async options=>{dialog=options;return true;},
      api:async(url,req)=>{
        body=JSON.parse(req.body);
        return {ok:true,source_deleted:!body.local_only,deleted:['11'],encrypted_chapters:4,keys:3,
          source_encrypted_chapters:6,source_keys:5};
      },applyLocalLists(){}
    });
    await ctx.$('#btn-local-delete').onclick();
    assert.equal(body.local_only,count!==6);assert.equal(dialog.offerLocal,count===6);
    assert.match(dialog.messageHtml,/内部副本.*4 章/);
    const receipt=ctx.$('#cache-delete-result').textContent;
    assert.match(receipt,/内部副本 4 章、3 份密钥/);
    if(count===6){
      assert.match(dialog.messageHtml,/原来源.*6 章，5 份密钥/);
      assert.match(receipt,/原来源 6 章、5 份密钥/);
    }else assert.match(receipt,/原来源未删除/);
  }
});

test('split import consumes the detected paths once and does not accept an incomplete result',async()=>{
  const calls=[];
  const ctx=setup(split+sourceDetails+source('function renderSplitProbe(', 'function nativeRootBridgeAvailable('),{
    splitSourceCard:()=>'<button>probe</button>',api:async(url,opts)=>{
      calls.push(JSON.parse(opts.body));return {ok:false,error:'candidate changed'};
    }
  });
  for(const key of ['db','books','keys'])ctx.$('#split-'+key+'-input').value='/sample';
  for(const resolved of [{...plannedPaths,keys:''},plannedPaths]){
    ctx.renderSplitProbe({resolved},ctx.splitPayload());
    await ctx.$('#btn-import-split-result').onclick();
    assert.equal(ctx.$('#split-result').innerHTML,'');
  }
  assert.deepEqual(calls,[{db_path:'/sample',books_path:'/sample',keys_path:'/sample',expected_resolved:plannedPaths}]);
  assert.match(ctx.messages.at(-1),/重新检测/);
});

test('source refresh is bound to the displayed mode and batch and only proceeds with current Root approval',async()=>{
  const posts=[];let prompt,loaded=0;
  const ctx=setup(requestIds+source("$('#btn-refresh').onclick=", "$('#btn-refresh-out').onclick=")+
    source('function nativeRootBridgeAvailable()', '\nif(!nativeRootBridgeAvailable()){'),{
    window:{CwmAndroid:{confirmRootImport:id=>{prompt=id;}}},
    cacheRevision:'A',cacheSourceMode:'combined',stateRequestId:0,mkIcon(){},
    loadState:async()=>{loaded++;return true;},
    postJson:async(url,payload)=>{
      posts.push(JSON.parse(JSON.stringify(payload)));
      return {ok:false,no_source:!payload.source_mode,error:'changed'};
    }
  });
  const refresh=ctx.$('#btn-refresh').onclick;
  await refresh();assert.equal(prompt,undefined);assert.equal(loaded,1);
  ctx.cacheSourceMode='root_split';
  const stale=refresh();ctx.cacheRevision='B';ctx.window.cwmConfirmRootImport(prompt,'');await stale;
  const cancelled=refresh();ctx.window.cwmConfirmRootImport(prompt,'取消');await cancelled;
  const accepted=refresh();ctx.window.cwmConfirmRootImport('unrelated','');assert.equal(posts.length,1);
  ctx.window.cwmConfirmRootImport(prompt,'');await accepted;
  ctx.cacheSourceMode='';await refresh();
  assert.match(ctx.messages.at(-1),/未保存导入来源/);
  assert.deepEqual(posts,[{cache_revision:'A',source_mode:'combined'},
    {cache_revision:'B',source_mode:'root_split'},{cache_revision:'B',source_mode:''}]);
  assert.equal(ctx.$('#btn-refresh').disabled,false);
});

test('favourite-only revision refreshes sources and retains unsubmitted inputs',async()=>{
  let revision=1,reads=0;
  const ctx=setup(source('let uiRevision=null','async function loadOutputsFromLegacyState(')+
    source('let favSources=', 'function bindSrcActions(')+'uiRevision=1;loadExportDir.revision=1;',{
    loginStatusBusy:false,loginRevision:'login',loginRetryAt:0,_onlineStatusRequestId:0,
    onPolling:false,polling:false,authActionBusy:false,loadExportDir:async()=>{},
    pollApi:async()=>({revision}),api:async()=>{reads++;return {sources:[{path:'/fav'+revision}],saved:'/saved'};},
    bindSrcActions(){},bindImport(){},srcCard:item=>item.path,importPathInputs:['#src-input']
  });
  const draft=ctx.$('#src-input');draft.value='/unsaved';draft.dataset.userTouched='1';
  await ctx.checkUiRevision();await new Promise(r=>setImmediate(r));
  revision=2;vm.runInContext('uiRevision=2;loadExportDir.revision=2',ctx);
  await ctx.checkUiRevision();await new Promise(r=>setImmediate(r));
  await ctx.checkUiRevision();
  assert.equal(reads,2);assert.equal(ctx.$('#src-list').innerHTML,'/fav2');assert.equal(draft.value,'/unsaved');
});

test('local enqueue acknowledgement preserves a newer selection of the same book only',async()=>{
  let release;
  const ctx=setup(sourceDetails+source("$('#btn-go').onclick=","$('#btn-local-delete').onclick="),{
    selected:new Set(),cacheRevision:'A',updateFloat(){},updateAllLocalSelections(){},
    startDecrypt:()=>new Promise(resolve=>{release=resolve;})
  });
  ctx.setLocalSelected('11',true);ctx.setLocalSelected('12',true);
  const pending=ctx.$('#btn-go').onclick();
  ctx.setLocalSelected('11',false);ctx.setLocalSelected('11',true);
  release(true);await pending;
  assert.deepEqual([...ctx.selected],['11']);
});

test('hidden outputs need explicit review for delete, download and export, including automatic cleanup',async()=>{
  const dialogs=[];
  const ctx=setup(output+source('// 批量删除\n', '// 导出目录与自动清理设置')+
    source('// 批量导出到已设置目录','// 下载到发起请求的当前设备')+
    source('async function downloadSelectedOutputsToCurrentDevice()', "$('#btn-out-download').onclick="),{
    allOutputs:[{name:'Visible.txt',type:'txt',version:'new'},{name:'Hidden.epub',type:'epub',version:'original'}],
    outSel:new Set(['Hidden.epub']),outFilter:'txt',
    exportDir:'/dest',exportAutoCleanup:true,exportCleanupSaving:false,exportOptions:{},
    confirmDialog:async dialog=>{dialogs.push(dialog);return false;}
  });
  await ctx.$('#btn-out-delete').onclick();
  await ctx.downloadSelectedOutputsToCurrentDevice();
  await ctx.$('#btn-out-export').onclick();
  assert.equal(dialogs.length,3);
  for(const d of dialogs)assert.match(d.message,/隐藏了 1 个.*\n• Hidden\.epub/);
  assert.match(dialogs[2].message,/自动清理/);
  const selection=ctx.chosenOutputs();
  ctx.confirmDialog=async()=>{ctx.setOutputSelected('Hidden.epub',false);ctx.setOutputSelected('Hidden.epub',true);return true;};
  assert.equal(await ctx.confirmOutputs(selection,'删除'),false);
});

test('batch export keeps each failed copy, attachment and cleanup result available',()=>{
  const ctx=setup(reportOutput);
  ctx.showExportReport('导出部分失败',{copied:['one.txt'],failed:['two.txt','three.txt'],
    failed_details:[{name:'two.txt',error:'unavailable'},{name:'three.txt',error:'no space'}],
    optional_failed:['pictures/one'],optional_missing:['chapters/one'],cleanup_failed:['one.txt']});
  const text=ctx.$('#export-report-body').textContent;
  assert.match(text,/two.txt.*unavailable/);assert.match(text,/three.txt.*no space/);
  assert.match(text,/附加项失败\n• pictures\/one/);assert.match(text,/附加项不完整\n• chapters\/one/);
  assert.match(text,/未能清理\n• one.txt/);assert.equal(ctx.$('#export-report').hidden,false);
});

test('reopening a reset form preserves both an in-flight request and its cooldown',async()=>{
  let sent=0,respond;
  const ctx=loginPage({authApi:()=>{sent++;return new Promise(resolve=>{respond=resolve;});}});
  const button=ctx.$('#btn-reset-code');
  ctx.resetPanel(true);
  const first=button.onclick();
  ctx.resetPanel(false);ctx.resetPanel(true);
  assert.equal(button.disabled,true);
  await button.onclick();
  assert.equal(sent,1);
  respond({ok:true});await first;
  ctx.resetPanel(false);ctx.resetPanel(true);
  await button.onclick();
  assert.equal(sent,1);
  assert.equal(button.disabled,true);
  assert.match(button.textContent,/^\d+s$/);
});

test('editing the verification code does not invalidate the resend acknowledgement',async()=>{
  let respond,sent=0;
  const ctx=loginPage({authApi:()=>{sent++;return new Promise(resolve=>{respond=resolve;});}});
  const button=ctx.$('#btn-pwd-resend');
  const request=button.onclick();
  ctx.$('#pwd-code').value='1234';
  respond({ok:true});await request;
  await button.onclick();
  assert.equal(sent,1);
  assert.equal(ctx.$('#pwd-code').value,'1234');
  assert.equal(button.disabled,true);
});

test('tasks use the original finish time and fall back to enqueue time for legacy records',()=>{
  let rows;
  const ctx=setup(source('function _downloadTaskKey(', 'async function syncCompletedOutputs(')+
    source('const _loggedTaskKeys=', 'function formatResultText('),{
    localStorage:{getItem:()=>null,setItem:(key,value)=>{rows=JSON.parse(value);}}
  });
  ctx.logTaskOnce([{task_id:'1',ts:10,finished_at:13.125},{task_id:'2',ts:14.5}]);
  assert.deepEqual(rows.map(row=>row.t),[14500,13125]);
});

test('same selection reopened before a late completion requires confirmation before resubmitting',async()=>{
  let accepted,sends=0,asked=0;
  const ctx=setup(source('function checkedChapterIds(', 'const _outputsSyncedForDoneTasks='),{
    _chapModalBid:'1',_chapSeq:6,loginRevision:'A',_chapModalName:'A',_chapSelectionData:{login_revision:'A'},
    closeChapModal(){assert.fail('the reopened dialog must stay open');},
    onlineDownload:async(b,c,n,ids,callback)=>{sends++;accepted=callback;},
    confirmDialog:async()=>{asked++;return false;}
  });
  ctx.$('#chap-list').querySelectorAll=()=>[{dataset:{chapterId:'42'}}];
  const button=ctx.$('#chap-modal-ok');
  await button.onclick();
  ctx._chapSeq++;
  accepted({task_id:'original',status:'running'});
  assert.equal(button.disabled,true);
  ctx.showRecoveredSelection([{task_id:'original',status:'done'}]);
  assert.equal(button.disabled,false);
  assert.equal(button.textContent,'重新下载');
  assert.match(ctx.$('#chap-feedback').textContent,/完成/);
  await button.onclick();
  assert.equal(asked,1);
  assert.equal(sends,1);
});

test('clearing the task sheet sends only IDs already rendered in a terminal state',async()=>{
  const calls=[];
  let click;
  const ctx=setup(source('function renderDlSheet(', '// 悬浮下载按钮：')+
    source('// 下载任务面板交互','window.addEventListener(\'storage\''),{
      document:{addEventListener:(type,handler)=>{click=handler;}},
      authApi:async(url,opts)=>calls.push(JSON.parse(opts.body)),refreshTasksOnce(){},
      _dlPanels:{},_downloadTaskKey:t=>t.task_id,isDlSheetVisible:()=>false,
      _mkPanel:()=>({el:{},badgeSlot:{},msgEl:{},fracEl:{},speedEl:{},tnameEl:{},fill:{style:{}},pctEl:{},cur:0}),
      formatResultText:String,esc:String
  });
  const body=ctx.$('#dl-sheet-body');
  body.children=[];body.insertBefore=el=>body.children.push(el);
  const rows=[{task_id:'T',status:'done'},{task_id:'W',status:'queued'}];
  ctx.renderDlSheet(rows,{});
  rows[1].status='error';
  await click({target:{closest:id=>id==='#dl-sheet-clear'}});
  assert.deepEqual(calls,[{task_ids:['T']}]);
});

test('single-file saves replace the previous report with the actual name without touching a selection',()=>{
  const ctx=setup(output+reportOutput+source('window.cwmNativeDownloadResult=', 'const nativeDirButton='),{
    nativeDownload:{id:'pending'},outSel:new Set(['A.txt']),loadNativeDownloadDirectory(){}
  });
  ctx.showExportReport('old',{saved_names:['A-1.txt']},true);
  const reply=ctx.window.cwmNativeDownloadResult;
  assert.equal(reply({batch:false,type:'completed',files:['A-2.txt'],directory:'Books',clear_selection:true}),true);
  assert.match(ctx.messages.at(-1),/A-2\.txt/);
  assert.equal(ctx.$('#save-report-body').textContent,'已保存\n• A-2.txt');
  assert.deepEqual([...ctx.outSel],['A.txt']);
  assert.equal(ctx.nativeDownload.id,'pending');
  assert.equal(reply({batch:true,type:'completed',files:['A-3.txt'],request_id:'unrelated'}),false);
  assert.equal(ctx.$('#save-report-body').textContent,'已保存\n• A-2.txt');
});

test('a successful but late acknowledgement connects the reopened picker to the actual task result',async()=>{
  let acknowledge,dialog,posts=0;
  const task={task_id:'late',book_id:'1',status:'done',message:'done',
    result:{got:1,locked:1,failed:1,pending:0,missing_images:2}};
  const ctx=taskPage({
    _chapModalBid:'1',_chapSeq:2,_chapModalName:'A',_chapSelectionData:{login_revision:'r1'},
    closeChapModal(){assert.fail('reopened selection');},
    fetchJsonWithTimeout:async(url,o)=>{
      posts++;
      task.request_id=JSON.parse(o.body).request_id;
      return new Promise(resolve=>{acknowledge=()=>resolve({ok:true,task_id:task.task_id,request_id:task.request_id});});
    },
    pollApi:async()=>({running:false,tasks:[task]}),logTaskOnce:()=>false,
    loadOutputsFromLegacyState:async()=>{},confirmDialog:async opts=>{dialog=opts;return false;}
  });
  vm.runInContext(source('function checkedChapterIds(', 'const _outputsSyncedForDoneTasks='),ctx);
  ctx.$('#chap-list').querySelectorAll=()=>['11','12','13'].map(chapterId=>({dataset:{chapterId}}));
  const button=ctx.$('#chap-modal-ok');
  const started=button.onclick();ctx._chapSeq++;acknowledge();
  await started;await new Promise(resolve=>setImmediate(resolve));
  assert.equal(button.disabled,false);
  assert.equal(button.textContent,'重新下载');
  assert.match(ctx.$('#chap-feedback').textContent,/完成 1 章.*未购 1.*失败 1.*缺少插图 2/);
  await button.onclick();
  assert.match(dialog.message,/未购 1.*失败 1/);
  assert.equal(posts,1);
  assert.match(ctx.selectionOutcome({status:'done',message:'完成: 1 章\n未购 1 + 失败 1'}),/失败 1/);
});

test('a late receipt for a second range does not orphan the first selection',async()=>{
  const callbacks=[];
  let ids=['12'],asks=0;
  const ctx=setup(source('function checkedChapterIds(', 'const _outputsSyncedForDoneTasks='),{
    _chapModalBid:'1',_chapSeq:1,_chapModalName:'Book',loginRevision:'A',_chapSelectionData:{login_revision:'A'},
    closeChapModal(){},onlineDownload:async(b,c,n,selected,accept)=>callbacks.push(accept),
    confirmDialog:async()=>{asks++;return false;}
  });
  const button=ctx.$('#chap-modal-ok'),list=ctx.$('#chap-list');
  list.querySelectorAll=()=>ids.map(chapterId=>({dataset:{chapterId}}));
  list._selectionSerial=0;
  await button.onclick();ctx._chapSeq++;
  callbacks[0]({task_id:'first',status:'running'});
  assert.equal(button.disabled,true);
  ids=['12','13'];list._selectionSerial++;button.disabled=false;
  await button.onclick();
  ids=['12'];list._selectionSerial++;ctx.showRecoveredSelection();
  callbacks[1]({task_id:'second',status:'accepted'});
  ctx.showRecoveredSelection([{task_id:'first',status:'done',result:{got:1}},
    {task_id:'second',status:'done',result:{got:2}}]);
  assert.equal(button.disabled,false);
  assert.match(ctx.$('#chap-feedback').textContent,/完成 1 章/);
  await button.onclick();assert.equal(asks,1);assert.equal(callbacks.length,2);
  ids=['13','12'];list._selectionSerial++;ctx.showRecoveredSelection();
  assert.match(ctx.$('#chap-feedback').textContent,/完成 2 章/);
});

test('a different selection receipt cannot cancel a pending retry confirmation',async()=>{
  const accepted=[],sent=[];
  let ids=['12'],confirm;
  const ctx=setup(source('function checkedChapterIds(', 'const _outputsSyncedForDoneTasks='),{
    _chapModalBid:'10',_chapSeq:1,_chapModalName:'Book',loginRevision:'A',_chapSelectionData:{login_revision:'A'},
    closeChapModal(){},onlineDownload:async(b,c,n,selected,callback)=>{sent.push([...selected]);accepted.push(callback);},
    confirmDialog:()=>new Promise(resolve=>{confirm=resolve;})
  });
  const button=ctx.$('#chap-modal-ok'),list=ctx.$('#chap-list');
  list.querySelectorAll=()=>ids.map(chapterId=>({dataset:{chapterId}}));
  list._selectionSerial=1;
  await button.onclick();ctx._chapSeq++;
  accepted[0]({task_id:'one',status:'done',result:{got:1}});
  ids=['12','13'];list._selectionSerial++;await button.onclick();
  ids=['12'];list._selectionSerial++;ctx.showRecoveredSelection();
  const retry=button.onclick();
  accepted[1]({task_id:'two',status:'accepted'});
  confirm(true);await retry;
  assert.deepEqual(sent,[['12'],['12','13'],['12']]);
});

test('clearing a recovered task elsewhere enables a confirmed retry only after a fresh successful poll',async()=>{
  let accepted,dialog,posts=0,confirm=false;
  const ctx=setup(source('function checkedChapterIds(', 'const _outputsSyncedForDoneTasks='),{
    _chapModalBid:'1',_chapSeq:7,_chapModalName:'A',loginRevision:'A',_chapSelectionData:{login_revision:'A'},
    closeChapModal(){},onlineDownload:async(b,c,n,ids,callback)=>{posts++;accepted=callback;},
    confirmDialog:async opts=>{dialog=opts;return confirm;}
  });
  ctx.$('#chap-list').querySelectorAll=()=>[{dataset:{chapterId:'11'}}];
  const button=ctx.$('#chap-modal-ok');
  await button.onclick();ctx._chapSeq++;
  accepted({task_id:'T',status:'running'});
  ctx.showRecoveredSelection([],new Set());
  assert.equal(button.disabled,true);
  ctx.showRecoveredSelection([]);
  assert.equal(button.disabled,false);
  assert.match(ctx.$('#chap-feedback').textContent,/核对下载历史和成品/);
  ctx._chapSeq++;ctx.showRecoveredSelection();
  await button.onclick();
  assert.match(dialog.message,/找不到原任务/);assert.equal(posts,1);
  confirm=true;await button.onclick();
  assert.equal(posts,2);
});

test('reset code distinguishes an explicit rejection from lost replies and server cooldowns',async()=>{
  for(const [label,reply,expected,seconds] of [
    ['validation',{status:400,data:{ok:false,error:'invalid input'}},/invalid input/,0],
    ['ambiguous',{status:400,data:{ok:false,error:'failed',send_uncertain:true}},/未确认/,60],
    ['network',{status:500,data:{ok:false,error:'offline'}},/未确认/,60],
    ['cooldown',{ok:false,error:'wait',retry_after_seconds:8},/wait/,8],
    ['normal',{ok:true},/已发送/,60]
  ]){
    const ctx=loginPage({authApi:async()=>{if(reply.status)throw reply;return reply;}});
    ctx.resetPanel(true);
    const button=ctx.$('#btn-reset-code');
    await button.onclick();
    assert.match(ctx.messages.at(-1),expected,label);
    assert.equal(button.disabled,!!seconds,label);
    if(seconds)assert.equal(button.textContent,seconds+'s',label);
  }
});

test('changing transport or device settings cannot reset a pending send or its cooldown',async()=>{
  const sends=[];let release,mode='compat';
  const ctx=loginPage({
    selectedDeviceContext:()=>({device_mode:mode}),
    authApi:async(url,options)=>{sends.push(JSON.parse(options.body));return new Promise(resolve=>{release=resolve;});}
  });
  ctx.resetPanel(true);
  const button=ctx.$('#btn-reset-code');
  const first=button.onclick();
  ctx.$('#on-transport').value='okhttp';ctx.invalidateVerificationInputs();
  assert.equal(button.disabled,true);
  await button.onclick();assert.equal(sends.length,1);
  release({ok:true});await first;
  mode='real';ctx.invalidateVerificationInputs();
  assert.equal(button.disabled,true);await button.onclick();assert.equal(sends.length,1);
  ctx.$('#reset-name').value='second';ctx.$('#reset-name').events.input();
  assert.equal(button.disabled,false);
  const second=button.onclick();
  assert.equal(sends[1].transport_backend,'okhttp');
  assert.equal(sends[1].device_mode,'real');
  release({ok:true});await second;
});

test('a later finish sorts first even after 30 newer submissions finish earlier',()=>{
  let saved;
  const ctx=setup(source('function _downloadTaskKey(', 'async function syncCompletedOutputs(')+
    source('const _loggedTaskKeys=', 'function formatResultText('),{
      localStorage:{getItem:key=>key==='cwm-dllog'?saved:null,setItem:(key,value)=>{saved=value;}}
    });
  const waiting=Array.from({length:30},(_,i)=>({task_id:'queued'+i,ts:i+15,finished_at:60,status:'error'}));
  ctx.logTaskOnce(waiting);
  ctx.logTaskOnce([{task_id:'first',ts:10,finished_at:61,status:'done'},...waiting]);
  const rows=JSON.parse(saved);
  assert.equal(rows.length,30);assert.equal(rows[0].key,'first');assert.equal(rows[0].t,61000);
  assert.equal(rows[1].key,'queued29');
});

test('the address selector copies a single selected LAN URL and survives address refresh',async()=>{
  const addresses=['http://192.0.2.1:8080','http://198.51.100.1:8080'],copies=[];
  let copy,select;
  const ctx=setup(source('let networkRequestId=', 'const _optionalScripts=')+
    source('  /* 复制地址 */','  /* 底部检查更新 */'),{
    navigator:{clipboard:{writeText:async text=>copies.push(text)}},
    document:{
      querySelectorAll:()=>[{getAttribute:()=>'network-lan-url',addEventListener:(event,fn)=>{copy=fn;}}],
      getElementById:()=>ctx.$('#network-lan-url'),
      createElement:tag=>tag==='select'?{setAttribute(){},appendChild(o){if(!this.value)this.value=o.value;}}:{}
    },
    pollApi:async()=>({lan_enabled:true,lan_requested:true,lan_urls:addresses}),location:{origin:'http://localhost'}
  });
  const lan=ctx.$('#network-lan-url');
  lan.querySelector=()=>select;lan.appendChild=node=>{select=node;};
  await ctx.loadNetworkAddresses();
  copy();select.value=addresses[1];await ctx.loadNetworkAddresses();copy();
  assert.deepEqual(copies,addresses);
});

test('compatibility mode displays the local model while keeping it out of the login payload',()=>{
  assert.match(html,/本机读取设备信息.*在线请求不发送本机型号/);
  const mode={value:'compat'};
  const ctx=setup(source('const DEVICE_MODE_STORAGE_KEY=', 'const TRANSPORT_STORAGE_KEY='),{
    loginRevision:'A',window:{CwmAndroid:{getDeviceProfile:()=>JSON.stringify({
      device_manufacturer:'Maker',device_model:'Model',android_version:'17',sdk_int:37
    })}},document:{querySelector:()=>mode}
  });
  ctx.updateDeviceModeStatus();
  assert.match(ctx.$('#online-device-status').textContent,/Maker Model/);
  assert.deepEqual(Object.keys(ctx.authPayload({}).device_profile),[]);
  mode.value='real';
  assert.equal(ctx.authPayload({}).device_profile.device_model,'Model');
});

test('closing a nested dialog re-announces the remaining overlay to Android',()=>{
  const open=new Set(),flags=[];
  const ctx=setup(source('/* ===== 浮层状态同步给原生','</script>'),{
    window:{CwmAndroid:{setOverlayOpen:value=>flags.push(value)}},
    document:{getElementById:id=>({classList:{contains:()=>open.has(id)}})}
  });
  const sync=ctx.window.cwmSyncOverlayFlag;
  open.add('chap-modal');sync();
  open.add('cfm-mask');sync();
  open.delete('cfm-mask');sync();sync();
  open.delete('chap-modal');sync();
  assert.deepEqual(flags,[true,true,true,false]);
});

test('custom day and night colors preserve hue, saturation and precise brightness through black',()=>{
  const changes={},range={addEventListener:(type,handler)=>{changes[type]=handler;}};
  const ctx=setup(source('  const DEFAULT_CUSTOM=', '  function hexToRgb(')+
    source('  const wheelDrafts=', '  hexInput.addEventListener('),{
      draftCustom:{day:'#168AF4',night:'#742ABA'},editingCustomTarget:'day',wheelState:null,
      wheel:{style:{setProperty(){}},setAttribute(){},addEventListener(){}},wheelThumb:{style:{}},
      valueRange:range,hexInput:{},document:{querySelectorAll:()=>[]},
      updateCustomPreviews(){},setAccentVars(){},customPalette:()=>({})
    });
  ctx.syncWheelUI();
  const day=range.value;
  range.value=1;changes.input();
  range.value=0;changes.input();
  assert.equal(ctx.hexInput.value,'#000000');
  ctx.editingCustomTarget='night';ctx.syncWheelUI();
  const night=range.value;
  range.value=0;changes.input();
  ctx.editingCustomTarget='day';ctx.syncWheelUI();
  range.value=day;changes.input();assert.equal(ctx.hexInput.value,'#168AF4');
  ctx.editingCustomTarget='night';ctx.syncWheelUI();
  range.value=night;changes.input();assert.equal(ctx.hexInput.value,'#742ABA');
});

test('the cache page reports database backups and explains quarantined resume files before and after removal',async()=>{
  let dialog;
  const ctx=setup(sourceDetails+source('function showImportResult(', "$('#btn-refresh').onclick=")+
    source("$('#btn-local-delete').onclick=", "$('#btn-manual-go').onclick="),{
    selected:new Set(['1']),cacheRevision:'A',cacheSourceDelete:false,stateRequestId:0,
    confirmDialog:async opts=>{dialog=opts;return true;},applyLocalLists(){},
    api:async()=>({ok:true,deleted:['1'],encrypted_chapters:2,keys:0,database_unavailable:true,
      removed_resume_chapters:2,resume_backup:'/backup/1'})
  });
  ctx.showImportResult({database_backup:'/old/db'},'导入成功');
  assert.match(ctx.$('#cache-db-backup').textContent,/已备份至 \/old\/db/);
  assert.equal(ctx.$('#cache-db-backup').hidden,false);
  await ctx.$('#btn-local-delete').onclick();
  assert.match(dialog.messageHtml,/续传正文将移至内部备份/);
  assert.match(ctx.$('#cache-delete-result').textContent,/已隔离 2 份续传正文.*\/backup\/1.*原库和密钥已保留/);
});

test('only a confirmed login for this revision can announce success',async()=>{
  for(const state of ['active','other','expired','empty','offline']){
    const ctx=setup(source('let _onlineStatusRequestId=', 'function invalidateLoginView(')+
      source('async function onStatus(', "$('#btn-auth-retry')")+
      source('async function _afterLogin(', 'async function loginFailed('),{
      _showOnlineAuthStatusFailure(){},_hideOnlineAuthStatus(){},_resetOnlineAuthVisualState(){},
      dismissLoginVerification(){},invalidatePhoneSms(){},invalidatePasswordCode(){},invalidateResetCode(){},
      authFailureText:e=>e.message,pendingDownloads:new Map(),unconfirmedDownloads:new Map(),_chapModalBid:null,clearShelf(){},
      _showOnlineUserState(){},loadShelf(){},showWallet(){},icon(){},getComputedStyle:()=>({display:'none'}),
      authApi:async()=>({logged_in:state==='active'||state==='other',login_revision:state==='other'?'C':'B',
        info:state==='empty'?null:{reader_name:'user',temporary:state==='offline',error:'检查未通过'}})
    });
    await ctx._afterLogin({ok:true,login_revision:'B'},'first');
    assert.equal(ctx.messages.some(m=>m.includes('登录成功')),state==='active',state);
    if(state==='empty'||state==='expired')assert.equal(ctx.$('#online-loginbox').style.display,'block');
    if(state==='offline')assert.match(ctx.messages.at(-1),/登录状态检查失败/);
    if(state==='expired')assert.match(ctx.messages.at(-1),/登录态失效/);
  }
});

test('a confirmed password change survives a negative or superseded login check',async()=>{
  for(const status of ['active','expired','other','aborted']){
    const ctx=loginPage({
      authApi:async()=>({ok:true,password_changed:true,auto_login:true,login_revision:'changed'}),
      onStatus:async()=>{
        if(status==='aborted')throw new Error('status aborted');
        ctx.loginRevision=status==='other'?'other':'changed';
        return status!=='expired';
      }
    });
    ctx.$('#reset-name').value='first';
    ctx.$('#reset-code').value='1234';
    ctx.$('#reset-pass').value=ctx.$('#reset-pass-confirm').value='new input';
    await ctx.$('#btn-reset-submit').onclick();
    assert.match(ctx.messages.at(-1),/密码修改成功/);
    assert.equal(ctx.messages.some(m=>m.includes('已自动登录')),status==='active');
  }
});

test('failed automatic login keeps the confirmed password change visible after the real status check',async()=>{
  for(const info of [null,{error:'旧账号失效'},{temporary:true,error:'复查超时'}]){
    const calls=[];
    const ctx=loginPage({
      _onlineStatusRequestId:0,loginRetryDelay:3000,_chapModalBid:null,
      _showOnlineAuthChecking(){},_hideOnlineAuthStatus(){},_resetOnlineAuthVisualState(){},
      _showOnlineAuthStatusFailure(){},clearShelf(){},
      authApi:async url=>{
        calls.push(url);
        if(url.endsWith('/modify'))return {ok:true,password_changed:true,auto_login:false};
        return {logged_in:false,login_revision:'initial',info};
      }
    });
    vm.runInContext(source('function scheduleLoginRetry()', 'function invalidateLoginView(')+
      source('async function onStatus(', "$('#btn-auth-retry')"),ctx);
    ctx.resetPanel(true);
    ctx.$('#reset-code').value='1234';
    ctx.$('#reset-pass').value=ctx.$('#reset-pass-confirm').value='new input';
    await ctx.$('#btn-reset-submit').onclick();
    assert.deepEqual(calls,['/api/online/password_reset/modify','/api/online/status']);
    assert.match(ctx.messages.at(-1),/密码修改成功.*自动登录失败.*新密码登录/);
  }
});

function resendPage(overrides={}){
  let now=1000;
  const ticks=[];
  const ctx=loginPage({
    Date:{now:()=>now},setInterval(fn){ticks.push(fn);return 77;},
    loginRetryAt:0,resumePausedPolls(){},checkUiRevision(){},
    authApi:async()=>({ok:true,code_sent:true,sms_session_id:'sent',retry_after_seconds:60}),
    ...overrides
  });
  ctx.document.documentElement={classList:{toggle(){}}};
  vm.runInContext(source('function syncPageActivity()', "document.addEventListener('visibilitychange',syncPageActivity);"),ctx);
  return {ctx,ticks,advance:ms=>{now+=ms;}};
}

test('secondary sends keep their cooldown on uncertain replies and password edits',async()=>{
  for(const kind of ['lost','partial','uncertain','success','wait']){
    let sends=0;
    const {ctx,advance}=resendPage({authApi:async url=>{
      if(url.endsWith('/password_login'))return {ok:false,need_code:true,code_sent:false};
      sends++;
      if(kind==='lost')throw new TypeError('offline');
      if(kind==='partial')return {};
      if(kind==='uncertain')return {ok:false,send_uncertain:true};
      if(kind==='wait')return {ok:false,retry_after_seconds:7,error:'冷却中'};
      return {ok:true};
    }});
    const resend=ctx.$('#btn-pwd-resend'),password=ctx.$('#pwd-pass');
    await resend.onclick();
    if(!['success','wait'].includes(kind))assert.match(ctx.messages.at(-1),/未确认/);
    password.value+='!';password.events.input();
    await ctx.$('#btn-pwd-login').onclick();
    assert.equal(ctx.$('#pwd-code-row').style.display,'flex');
    assert.equal(resend.disabled,true);
    await resend.onclick();
    assert.equal(sends,1);
    advance(kind==='wait'?7000:60000);ctx.syncPageActivity();
    assert.equal(resend.disabled,false);
    await resend.onclick();
    assert.equal(sends,2);
  }
});

test('secondary rejection permits correction and late replies stay bound to the original account',async()=>{
  let resolve;
  const {ctx}=resendPage({authApi:()=>new Promise(done=>{resolve=done;})});
  const resend=ctx.$('#btn-pwd-resend'),name=ctx.$('#pwd-name');
  const rejected=resend.onclick();resolve({ok:false,error:'拒绝'});await rejected;
  assert.equal(resend.disabled,false);
  const pending=resend.onclick();
  name.value='other';name.events.input();
  resolve({ok:true});await pending;
  assert.equal(resend.disabled,false);
  assert.equal(ctx.messages.at(-1),'拒绝');
  name.value='first';name.events.input();
  assert.equal(resend.disabled,true);
  ctx.loginRevision='new';ctx.invalidateVerificationInputs();
  assert.equal(resend.disabled,false);
});

test('all three resend buttons follow elapsed time, including a foreground event before the next tick',async()=>{
  const {ctx,ticks,advance}=resendPage();
  const buttons=['#btn-pwd-resend','#btn-reset-code','#btn-send-code'].map(ctx.$);
  ctx.$('#reset-name').value='fixture@example.invalid';
  for(const button of buttons)await button.onclick();
  assert.equal(ticks.length,3);
  advance(21500);
  for(const tick of ticks)tick();
  for(const button of buttons)assert.equal(button.textContent,'39s');
  advance(38499);ctx.syncPageActivity();
  for(const button of buttons){
    assert.equal(button.textContent,'1s');
    assert.equal(button.disabled,true);
  }
  advance(12001);ctx.syncPageActivity();
  for(const button of buttons){
    assert.equal(button.disabled,false);
    assert.equal(button._resendTimer,null);
    assert.equal(button._resendTick,null);
  }
});

test('an old countdown cannot end a new cooldown or unlock a pending send on another target',async()=>{
  for(const [action,field,replacement] of [
    ['#btn-pwd-resend','#pwd-name','other'],['#btn-reset-code','#reset-name','other'],
    ['#btn-send-code','#code-name','12345679']
  ]){
    let reply;
    const {ctx,ticks,advance}=resendPage({authApi:()=>new Promise(resolve=>{reply=resolve;})});
    const sent={ok:true,code_sent:true,sms_session_id:'sent',retry_after_seconds:60};
    ctx.$('#reset-name').value='first';
    const button=ctx.$(action),input=ctx.$(field);
    const first=button.onclick();reply(sent);await first;
    const old=ticks.at(-1);
    advance(45000);
    input.value=replacement;input.events.input();
    const second=button.onclick();
    advance(16000);ctx.syncPageActivity();old();
    assert.equal(button.disabled,true);
    assert.match(button.textContent,/发送中/);
    reply(sent);await second;
    advance(5000);ctx.syncPageActivity();old();
    assert.equal(button.textContent,'55s');
    assert.equal(button.disabled,true);
    advance(55000);ticks.at(-1)();
    assert.equal(button.disabled,false);
  }
});

test('a cooldown ending during SMS login keeps resend disabled until submission finishes',async()=>{
  let respond;
  const {ctx,ticks,advance}=resendPage({
    authApi:async url=>url.endsWith('/login')?new Promise(resolve=>{respond=resolve;}):
      {ok:true,code_sent:true,sms_session_id:'sent',retry_after_seconds:5},
    _afterLogin(){}
  });
  const send=ctx.$('#btn-send-code');
  await send.onclick();
  ctx.$('#code-val').value='1234';
  const request=ctx.$('#btn-code-login').onclick();
  advance(7000);ctx.syncPageActivity();ticks[0]();
  assert.equal(send.disabled,true);
  assert.equal(send._resendTimer,null);
  respond({ok:false});await request;
  assert.equal(send.disabled,false);
});

test('a partial response cannot confirm a password change or imply automatic login',async()=>{
  for(const reply of [{ok:true},{ok:true,password_changed:false,auto_login:true},
                      {ok:true,password_changed:true,login_revision:'changed'}]){
    let posts=0,checks=0;
    const ctx=loginPage({
      authApi:async()=>{posts++;return reply;},
      onStatus:async()=>{checks++;ctx.loginRevision='changed';return true;}
    });
    vm.runInContext(source('async function loginFailed(', 'let _pendingGeetest='),ctx);
    ctx.$('#reset-name').value='first';
    ctx.$('#reset-code').value='1234';
    ctx.$('#reset-pass').value=ctx.$('#reset-pass-confirm').value='new input';
    await ctx.$('#btn-reset-submit').onclick();
    assert.equal(posts,1);
    assert.equal(checks,1);
    assert.doesNotMatch(ctx.messages.join(' '),/已自动登录/);
    assert.equal(ctx.messages.some(m=>m.includes('密码修改成功')),reply.password_changed===true);
    if(!reply.password_changed)assert.match(ctx.messages.at(-1),/结果未确认.*避免重复提交/);
  }
});

test('format-only phone edits preserve sends, codes, cooldowns and uncertain delivery lookups',async()=>{
  for(const state of ['sent','sending','lost','changed','invalid']){
    const calls=[];
    let resolve,reads=0;
    const sent={ok:true,sms_session_id:'original',code_sent:true,retry_after_seconds:60};
    const ctx=loginPage({
      authApi:async(url,o)=>{
        const action=url.split('/').at(-1);
        calls.push([action,JSON.parse(o.body)]);
        if(action==='send_code'){
          if(state==='lost')throw new TypeError('offline');
          return new Promise(r=>{resolve=r;});
        }
        if(action==='send_status')return ++reads===1?{ok:false}:sent;
        return {ok:false};
      },_afterLogin(){}
    });
    const name=ctx.$('#code-name'),button=ctx.$('#btn-send-code'),code=ctx.$('#code-val');
    const pending=button.onclick();
    if(state!=='sending'){if(resolve)resolve(sent);await pending;}
    code.value='1234';
    for(const number of ['+852 1234-5678','(1234) 5678']){
      name.value=number;name.events.input();
      assert.equal(code.value,'1234',state);
    }
    if(state==='sending'){resolve(sent);await pending;}
    if(state==='lost')assert.equal(button.textContent,'查询发送结果');
    else assert.equal(button._resendTimer,77);
    if(state==='changed'||state==='invalid'){
      name.value=state==='changed'?'12345679':'123';name.events.input();
      name.value='12345678';name.events.input();
      assert.equal(code.value,'');assert.equal(button.disabled,false);
      code.value='1234';await ctx.$('#btn-code-login').onclick();
      assert.equal(calls.length,1);continue;
    }
    await ctx.$('#btn-code-login').onclick();
    assert.deepEqual(calls.map(([action])=>action),state==='lost'?
      ['send_code','send_status','send_status','login']:['send_code','login']);
    assert.equal(calls.at(-1)[1].sms_session_id,'original');
    assert.equal(calls.at(-1)[1].phone_number,'2-12345678');
  }
});
