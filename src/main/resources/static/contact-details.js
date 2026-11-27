/* Contact detail layout approved in the 2026-10-12 preview. Native controls retain their owners. */
function initContactDetailsLayout() {
 'use strict';
 expertContactSharedNoteSectionTemplate=()=>'<section class="ec-section" data-role="expert-shared-note" aria-label="收发件箱备注"><div class="ec-text" data-role="note-content"></div><span class="ec-error" role="alert" hidden></span></section>';
 const presets=[...document.querySelectorAll('.layout-preset-btn')];
 function markPreset(id){presets.forEach(button=>{button.classList.toggle('fp-preset-active',button.id===id);button.setAttribute('aria-pressed',String(button.id===id));});}
 markPreset(!localStorage.getItem('contacts-list-width')||Number(localStorage.getItem('contacts-list-width'))===500?'btnLayoutWideList':'');
 presets.forEach(button=>button.addEventListener('click',()=>markPreset(button.id)));
 document.getElementById('contactsLayoutResizer')?.addEventListener('pointermove',event=>{if(event.buttons)markPreset('');});
 const originalSection=expertManualProfileSectionTemplate;
 const nativeShell=expertManualProfileShellTemplate,nativeJump=expertManualProfileJump;
 expertManualProfileShellTemplate=function(context){
  if(context?.delegated)return nativeShell(context);
  const groups=EXPERT_MANUAL_PROFILE_GROUPS, matching=groups.find(g=>g.key==='matching'),other=groups.filter(g=>g.key!=='matching');
  return expertContactSharedNoteSectionTemplate()+originalSection(matching)+
   `<section class="ec-section fp-profile"><nav class="ec-nav" aria-label="联系详情分组"><h3>专家资料</h3>${other.map(g=>`<button type="button" class="button ${g.key==='identity'?'secondary':''}" aria-pressed="${g.key==='identity'}" data-ec-jump="${g.key}">${g.label}</button>`).join('')}<button class="button" type="button" data-ec-jump="contact-info" aria-pressed="false">联系信息</button><button class="button fp-meeting-jump" type="button" data-meeting-jump>会议记录 ↓</button></nav>${other.map(g=>originalSection(g).replace('<section ',`<section ${g.key==='identity'?'':'hidden '}`)).join('')}<section class="fp-contact-info" data-fp-info hidden><div class="metadata-grid"></div></section></section>`+
   '<div data-meeting-records></div>'+groups.map(expertManualProfileEditorTemplate).join('');
 };
 expertManualProfileJump=function(session,key){
  if(session.delegated)return nativeJump(session,key);
  if(key==='matching')return session.editors.get(key)?.section.scrollIntoView({block:'nearest'});
  const info=session.host.querySelector('[data-fp-info]');if(info)info.hidden=key!=='contact-info';
  const infoButton=session.host.querySelector('[data-ec-jump="contact-info"]');infoButton?.classList.toggle('secondary',key==='contact-info');infoButton?.setAttribute('aria-pressed',String(key==='contact-info'));
  for(const g of EXPERT_MANUAL_PROFILE_GROUPS.filter(g=>g.key!=='matching')){
   const section=session.editors.get(g.key)?.section;if(section)section.hidden=g.key!==key;
   const button=session.host.querySelector(`[data-ec-jump="${g.key}"]`);button?.classList.toggle('secondary',g.key===key);button?.setAttribute('aria-pressed',String(g.key===key));
  }
 };
 // Rearrange existing nodes; native controls, asynchronous targets and handlers survive.
 function reorganizeContactPanel(root,session){
  const detail=session.host.closest('.detail'),contact=session.host.closest('[data-panel="contact"]');
  if(!detail||!contact)return;
  const tabs=detail.querySelector('.detail-sub-tabs');
  const panels={};let after=tabs.querySelector('[data-sub-tab="contact"]');
  for(const [key,label] of [['followup','跟进记录'],['attachments','附件资料']]){
   const button=document.createElement('button');button.type='button';button.className='detail-sub-tab';button.dataset.subTab=key;button.textContent=label;after.after(button);after=button;
   const panel=document.createElement('div');panel.className='detail-tab-panel fp-'+key;panel.dataset.panel=key;panel.hidden=true;detail.append(panel);panels[key]=panel;
  }
  for(const child of [...contact.children])if(child!==session.host)panels.followup.append(child);
  const info=session.host.querySelector('[data-fp-info] .metadata-grid');
  for(const card of [...panels.followup.querySelectorAll('.metadata-card')]){
   const label=card.querySelector('.metadata-card-header')?.textContent.trim()||'';
   if(/^(ORCID|国家 \/ 地区|国家 \/ 国籍|年龄 \/ 学历|当前单位 \/ 机构|专业关键词|邮箱别名)$/.test(label))info.append(card);
  }
  const docs=panels.followup.querySelector('#expertDocumentsSection');if(docs)panels.attachments.append(docs);
  // The no-contact presentation also has its own materials host.
  for(const host of [...panels.followup.querySelectorAll('.expert-materials')])panels.attachments.append(host);
  for(const grid of panels.followup.querySelectorAll('.metadata-grid'))if(!grid.children.length)grid.remove();
  for(const card of [...panels.followup.querySelectorAll('.metadata-card')]){
   const label=card.querySelector('.metadata-card-header')?.textContent.trim()||'';
   if(label==='阶段流转历史'||card.id==='expertOperatorLogsSection'){
    const fold=document.createElement('details');fold.className='fp-history span-all';const summary=document.createElement('summary');summary.textContent=label||'操作日志';card.before(fold);fold.append(summary,card);
   }
  }
  if(!panels.attachments.children.length)panels.attachments.innerHTML='<div class="metadata-card">暂无附件资料</div>';
  const back=root.querySelector('.back-to-list'),header=detail.querySelector('.expert-profile-header');
  if(back&&header){back.textContent='‹ 返回';header.prepend(back);}
  const note=session.host.querySelector('[data-role="expert-shared-note"]');
  if(note&&header){note.classList.add('fp-header-note');header.after(note);}
  const workflow=document.createElement('details');workflow.className='fp-workflow';
  const workflowSummary=document.createElement('summary');workflowSummary.textContent='流程状态与日志';workflow.append(workflowSummary);
  for(const child of [...panels.followup.children])workflow.append(child);
  ContactHistory.mount(panels.followup,session);
  panels.followup.prepend(workflow);
  activateDetailSubTab(tabs.querySelector('[data-sub-tab="contact"]'));
  const material=document.getElementById('expertMaterialRow'),main=document.querySelector('#contactHeadActions .contact-head-main-row');
  if(material&&main&&!material.closest('details')){
   const fold=document.createElement('details');fold.className='fp-material-menu';const summary=document.createElement('summary');summary.className='button';summary.textContent='材料状态 ▾';fold.append(summary,material);main.append(fold);
  }
 }
 const nativeActivate=activateDetailSubTab;
 activateDetailSubTab=function(button){nativeActivate(button);if(button?.dataset.subTab==='followup')ContactHistory.activate(button.closest('.detail').querySelector('[data-panel="followup"]'));};
 // Meeting records own video uploads; the retired standalone video panel is not mounted.
 mountExpertMeetingVideos=function(){return null;};
 const nativeMount=mountExpertManualProfile;
 mountExpertManualProfile=function(root,context){
  const session=nativeMount(root,context);if(!session)return session;
  if(session.delegated)return session;
  reorganizeContactPanel(root,session);
  ExpertMeetingRecords.mount(session);
  session.host.querySelector('[data-meeting-jump]')?.addEventListener('click',()=>session.host.querySelector('[data-meeting-records]').scrollIntoView({block:'start',behavior:'smooth'}));
  return session;
 };
 const nativeUnmount=unmountExpertManualProfileSession;
 unmountExpertManualProfileSession=function(session){if(session&&!session.closed&&!session.delegated)ExpertMeetingRecords.unmount();return nativeUnmount(session)};
 const listProfiles=new Map(),listNotes=new Map();
 function pruneCache(cache,limit=500){while(cache.size>limit)cache.delete(cache.keys().next().value);}
 function cachedRead(cache,key,url){if(!cache.has(key)){const pending=api(url).catch(e=>{if(cache.get(key)===pending)cache.delete(key);throw e});cache.set(key,pending);}return cache.get(key);}
 function matchingText(profile,name){return expertManualProfileFieldDisplay(EXPERT_MANUAL_PROFILE_FIELD_INDEX.get(name),profile);}
 function updateRowProfile(row,profile){row.querySelector('[data-list-research]').textContent=matchingText(profile,'researchAbility');row.querySelector('[data-list-match]').textContent=matchingText(profile,'companyMatchStatus');}
 function updateRowNote(row,text){const target=row.querySelector('[data-list-note]');if(target){target.textContent=text||'暂无备注';target.title=text||'暂无备注';}}
 const nativeRenderRows=renderContactListItems;
 renderContactListItems=function(){
  nativeRenderRows();
  const listEl=document.getElementById('contactList');
  const listRect=listEl&&typeof listEl.getBoundingClientRect==='function'?listEl.getBoundingClientRect():null;
  const entries=[...document.querySelectorAll('#contactList .expert-list-item')].map((row,index)=>{
   const contact=state.contacts.find(c=>String(c.orcidId)===row.dataset.orcid);if(!contact)return null;
   row.querySelector('.expert-meta').innerHTML='<span>科研能力 <b data-list-research>加载中…</b></span><span>匹配进度 <b data-list-match>加载中…</b></span>';
   const sub=row.querySelector('.expert-row-sub');if(contact.employment&&sub?.firstElementChild?.textContent===contact.employment)sub.firstElementChild.remove();
   const note=document.createElement('div');note.className='fp-list-note';note.innerHTML='<span>备注</span><span data-list-note>加载中…</span>';row.querySelector('.expert-row-main').after(note);
   const rect=typeof row.getBoundingClientRect==='function'?row.getBoundingClientRect():null;
   const visible=!listRect||!rect||listRect.height===0||(rect.bottom>=listRect.top-120&&rect.top<=listRect.bottom+120);
   const run=async()=>{
    if(!row.isConnected)return;
    const key=String(contact.orcidId),noteKey=String(contact.contactId);
    const profileRead=cachedRead(listProfiles,key,`/api/experts/manual-profile?expertId=${encodeURIComponent(key)}&level=${encodeURIComponent(contact.indexLevel||document.getElementById('expertIndexLevel').value)}`);
    const noteRead=contact.contactId?cachedRead(listNotes,noteKey,`/api/mail/contact-notes/${contact.contactId}`):null;
    await Promise.allSettled([
     profileRead.then(p=>{if(row.isConnected&&listProfiles.get(key)===profileRead)updateRowProfile(row,p)}).catch(()=>{if(row.isConnected&&!listProfiles.has(key)){row.querySelector('[data-list-research]').textContent='加载失败';row.querySelector('[data-list-match]').textContent='加载失败'}}),
     noteRead?noteRead.then(n=>{if(row.isConnected&&listNotes.get(noteKey)===noteRead)updateRowNote(row,n.note)}).catch(()=>{if(row.isConnected&&!listNotes.has(noteKey))updateRowNote(row,'备注加载失败')}):Promise.resolve(updateRowNote(row,'尚无收发件箱备注'))
    ]);
   };
   return {visible,index,run};
  }).filter(Boolean);
  entries.sort((a,b)=>(b.visible-a.visible)||(a.index-b.index));
  const jobs=entries.map(entry=>entry.run);
  let cursor=0;async function worker(){while(cursor<jobs.length){const job=jobs[cursor++];await job();}}
  for(let i=0;i<Math.min(4,jobs.length);i++)worker();
 };
 const nativeRenderProfile=expertManualProfileRenderValues;
 expertManualProfileRenderValues=function(session){nativeRenderProfile(session);if(session.profile){listProfiles.set(String(session.expertId),Promise.resolve(session.profile));for(const row of document.querySelectorAll('#contactList .expert-list-item'))if(row.dataset.orcid===String(session.expertId)&&row.querySelector('[data-list-research]'))updateRowProfile(row,session.profile);}};
 const nativeRenderNote=expertContactSharedNoteRender;
 expertContactSharedNoteRender=function(session){nativeRenderNote(session);const note=expertContactSharedNoteState(session);if(note&&!note.loading&&!note.error){listNotes.set(String(session.contactId),Promise.resolve({note:note.content}));for(const row of document.querySelectorAll('#contactList .expert-list-item'))if(row.dataset.contactId===String(session.contactId))updateRowNote(row,note.content);}};
 const quick=document.createElement('button');quick.type='button';quick.id='fpInvitedQuick';quick.className='button secondary';quick.textContent='有效 · 已邀约';quick.title='一键设置层级为有效、状态为已邀约；保留其他筛选条件';
 document.getElementById('filterToggleBtn').after(quick);
 function syncQuick(){const active=document.getElementById('expertIndexLevel').value==='APPLICATION'&&document.getElementById('contactStatusFilter').value==='INVITED';quick.classList.toggle('secondary',active);quick.setAttribute('aria-pressed',String(active));}
 quick.addEventListener('click',()=>{document.getElementById('expertIndexLevel').value='APPLICATION';const status=document.getElementById('contactStatusFilter');status.value='INVITED';status.dispatchEvent(new Event('change',{bubbles:true}));syncQuick();});
 document.getElementById('contactsFilterGroup').addEventListener('change',syncQuick);
 const nativeLoadContacts=loadContacts;
 loadContacts=async function(){pruneCache(listProfiles);pruneCache(listNotes);await nativeLoadContacts();syncQuick();};

 // 序号徽章、手动编辑、跨页全选、Excel 导出与脱敏简历导出。
 const selectedExperts=new Map();
 let serialBatchSeq=0;
 const serialCache=new Map();

 function ensureExportBar(){
  const listPanel=document.getElementById('contactsListPanel');
  const countInfo=document.getElementById('contactCountInfo');
  if(!listPanel||!countInfo)return null;
  let bar=document.getElementById('fpExportBar');
  if(bar)return bar;
  bar=document.createElement('div');
  bar.id='fpExportBar';
  bar.className='fp-export-bar';
  bar.innerHTML=
   '<div class="fp-export-select-group">'
   +'<label class="fp-export-check"><input type="checkbox" id="fpSelectPageCb"><span>本页全选</span></label>'
   +'<button type="button" class="button small" id="fpSelectAllMatchingBtn">全选全部</button>'
   +'<span class="fp-export-count" id="fpExportSelectedCount">已选 0 人</span>'
   +'<button type="button" class="button small" id="fpClearSelectionBtn" hidden>清空</button>'
   +'</div>'
   +'<div class="fp-export-action-group">'
   +'<button type="button" class="button small primary" id="fpExportExcelBtn">导出 Excel</button>'
   +'<button type="button" class="button small" id="fpExportCvBtn">导出脱敏简历</button>'
   +'</div>';
  countInfo.after(bar);

  document.getElementById('fpSelectPageCb').addEventListener('change',e=>{
   const checked=e.target.checked;
   document.querySelectorAll('#contactList .expert-select-cb:not(:disabled)').forEach(cb=>{
    cb.checked=checked;
    const orcid=cb.dataset.orcid;
    if(!orcid)return;
    if(checked){
     const item=(state.contacts||[]).find(c=>String(c.orcidId)===orcid)||{};
     selectedExperts.set(orcid,{expertId:orcid,contactId:item.contactId||null,displayName:item.displayName||item.email||orcid});
    }else{
     selectedExperts.delete(orcid);
    }
   });
   syncExportSelectionUi();
  });

  document.getElementById('fpSelectAllMatchingBtn').addEventListener('click',()=>selectAllMatchingExperts().catch(err=>showStatus(err.message,'error')));
  document.getElementById('fpClearSelectionBtn').addEventListener('click',()=>{
   selectedExperts.clear();
   document.querySelectorAll('#contactList .expert-select-cb').forEach(cb=>{cb.checked=false;});
   syncExportSelectionUi();
  });
  document.getElementById('fpExportExcelBtn').addEventListener('click',()=>startBatchExport('excel').catch(err=>showStatus(err.message,'error')));
  document.getElementById('fpExportCvBtn').addEventListener('click',()=>startBatchExport('cv').catch(err=>showStatus(err.message,'error')));
  return bar;
 }

 function syncExportSelectionUi(){
  const bar=ensureExportBar();
  if(!bar)return;
  const pageCbs=[...document.querySelectorAll('#contactList .expert-select-cb:not(:disabled)')];
  pageCbs.forEach(cb=>{
   const orcid=cb.dataset.orcid;
   if(orcid)cb.checked=selectedExperts.has(orcid);
  });
  const checkedOnPage=pageCbs.filter(cb=>cb.checked).length;
  const pageCb=document.getElementById('fpSelectPageCb');
  if(pageCb){
   pageCb.checked=pageCbs.length>0&&checkedOnPage===pageCbs.length;
   pageCb.indeterminate=checkedOnPage>0&&checkedOnPage<pageCbs.length;
  }
  const totalCount=Number(state.contactsTotalHits||0);
  const allBtn=document.getElementById('fpSelectAllMatchingBtn');
  if(allBtn){
   allBtn.textContent=totalCount>0?`全选全部 (${totalCount})`:'全选全部';
   allBtn.disabled=totalCount===0;
  }
  const countEl=document.getElementById('fpExportSelectedCount');
  if(countEl)countEl.textContent=`已选 ${selectedExperts.size} 人`;
  const clearBtn=document.getElementById('fpClearSelectionBtn');
  if(clearBtn)clearBtn.hidden=selectedExperts.size===0;
 }

 function buildCurrentMatchingFilterParams(){
  const params=new URLSearchParams();
  const level=document.getElementById('expertIndexLevel')?.value||'CANDIDATE';
  const operatorStatus=document.getElementById('contactStatusFilter')?.value||'';
  const needsAttention=document.getElementById('contactNeedsAttentionFilter')?.value||'';
  const replyMode=document.getElementById('contactReplyModeFilter')?.value||'';
  const emailDomain=document.getElementById('expertEmailDomainFilter')?.value||'';
  const region=document.getElementById('expertRegionFilter')?.value||'';
  const discipline=document.getElementById('expertDisciplineFilter')?.value||'';
  const tag=document.getElementById('expertTagFilter')?.value||'';
  const sortBy=document.getElementById('expertSortBy')?.value||'';
  const hIndexMin=document.getElementById('expertHIndexMinFilter')?.value||'';
  const citationMin=document.getElementById('expertCitationMinFilter')?.value||'';
  const recentYears=document.getElementById('expertRecentYearsFilter')?.value||'';
  const hasFieldEl=document.getElementById('expertHasFieldFilter');
  const hasField=hasFieldEl?.selectedOptions?Array.from(hasFieldEl.selectedOptions).map(o=>o.value):[];
  const expertTypes=typeof expertTypeActiveValues==='function'?expertTypeActiveValues():[];
  params.set('level',level);
  if(operatorStatus)params.set('operatorStatus',operatorStatus);
  if(needsAttention)params.set('needsAttention',needsAttention);
  if(replyMode)params.set('replyMode',replyMode);
  if(emailDomain)params.set('emailDomain',emailDomain);
  if(!(needsAttention||replyMode)){
   if(tag)params.set('tag',tag);
   if(region)params.set('region',region);
   if(discipline)params.set('discipline',discipline);
   if(sortBy)params.set('sortBy',sortBy);
   if(hIndexMin)params.set('hIndexMin',hIndexMin);
   if(citationMin)params.set('citationCountMin',citationMin);
   if(recentYears)params.set('recentYears',recentYears);
   hasField.forEach(f=>params.append('hasField',f));
   expertTypes.forEach(v=>params.append('expertType',v));
  }
  return params;
 }

 async function selectAllMatchingExperts(){
  const btn=document.getElementById('fpSelectAllMatchingBtn');
  const prevText=btn?btn.textContent:'';
  if(btn){btn.disabled=true;btn.textContent='获取中…';}
  try{
   const params=buildCurrentMatchingFilterParams();
   const data=await api(`/api/experts/export/matching-experts?${params}`);
   const items=Array.isArray(data.items)?data.items:[];
   selectedExperts.clear();
   items.forEach(item=>{
    if(item&&item.expertId)selectedExperts.set(String(item.expertId),item);
   });
   syncExportSelectionUi();
   showStatus(`已全选当前筛选结果共 ${selectedExperts.size} 位专家`,'ok');
  }finally{
   if(btn){btn.disabled=false;if(prevText)btn.textContent=prevText;}
   syncExportSelectionUi();
  }
 }

 function applyRowSerialBadge(row,serialCode){
  if(!row||!row.isConnected)return;
  const title=row.querySelector('.expert-title');
  if(!title)return;
  let badge=title.querySelector('[data-list-serial]');
  if(!serialCode){
   if(badge)badge.remove();
   return;
  }
  if(!badge){
   badge=document.createElement('span');
   badge.className='fp-serial-badge';
   badge.setAttribute('data-list-serial','');
   title.prepend(badge);
  }
  badge.textContent=serialCode;
 }

 async function refreshListSerialBadges(){
  const rows=[...document.querySelectorAll('#contactList .expert-list-item')];
  const ids=rows.map(r=>r.dataset.orcid).filter(Boolean);
  if(!ids.length)return;
  const seq=++serialBatchSeq;
  try{
   const resp=await api('/api/experts/serial-numbers/batch-query',{
    method:'POST',
    body:JSON.stringify({expertIds:ids})
   });
   if(seq!==serialBatchSeq)return;
   const map=(resp&&resp.serialNumbers)||{};
   rows.forEach(row=>{
    const id=row.dataset.orcid;
    if(!id)return;
    const code=map[id]||null;
    if(code)serialCache.set(id,code);
    else serialCache.delete(id);
    applyRowSerialBadge(row,code);
   });
  }catch(_e){
   // 列表序号徽章读取失败不阻断列表展示
  }
 }

 document.getElementById('contactList')?.addEventListener('change',e=>{
  const cb=e.target.closest('.expert-select-cb');
  if(!cb)return;
  const orcid=cb.dataset.orcid;
  if(!orcid)return;
  if(cb.checked){
   const item=(state.contacts||[]).find(c=>String(c.orcidId)===orcid)||{};
   selectedExperts.set(orcid,{expertId:orcid,contactId:item.contactId||null,displayName:item.displayName||item.email||orcid});
  }else{
   selectedExperts.delete(orcid);
  }
  syncExportSelectionUi();
 });

 const filterContainer=document.getElementById('contactsFilterGroup');
 const clearSelectedOnFilterChange=()=>{
  if(selectedExperts.size===0)return;
  selectedExperts.clear();
  syncExportSelectionUi();
 };
 filterContainer?.addEventListener('change',e=>{
  if(e.target?.id==='expertIndexSize')return;
  clearSelectedOnFilterChange();
 });
 filterContainer?.addEventListener('click',e=>{
  if(e.target.closest('.tag-chip')||e.target.closest('#contactClearFiltersBtn')||e.target.closest('#fpInvitedQuick')){
   clearSelectedOnFilterChange();
  }
 });

 const afterSerialRenderList=renderContactListItems;
 renderContactListItems=function(){
  afterSerialRenderList();
  ensureExportBar();
  syncExportSelectionUi();
  refreshListSerialBadges();
 };

 function renderDetailSerialBar(session,serialCode){
  const bar=session.host?.querySelector('[data-role="fp-serial-bar"]');
  if(!bar)return;
  const label=bar.querySelector('[data-serial-label]');
  if(label){
   label.textContent=serialCode?serialCode:'未分配';
   label.className=serialCode?'fp-serial-badge':'fp-serial-empty';
  }
 }

 function openSerialEditDialog(session,currentCode){
  const dialog=document.createElement('dialog');
  dialog.className='em-upload-dialog fp-serial-dialog';
  dialog.setAttribute('aria-label','编辑专家序号');
  dialog.innerHTML=
   '<form>'
   +'<header class="em-upload-head"><div class="em-upload-title"><h3>编辑专家序号</h3><span class="em-upload-subtitle">当前仅对「有效 · 已邀约」专家设置；不重复即可修改</span></div><button class="modal-close-btn" type="button" aria-label="关闭">×</button></header>'
   +'<div class="em-upload-body">'
   +'<label>序号<input name="serialCode" maxlength="32" placeholder="如 A2012、E2017（留空保存可清空）"></label>'
   +'<p class="fp-dialog-hint">将同时作为导出 Excel「序号」列及脱敏简历导出文件名（例如 A2012.pdf）。</p>'
   +'<span class="ec-error" role="alert" hidden></span>'
   +'</div>'
   +'<footer class="em-upload-actions">'
   +'<button class="button" type="button" data-serial-clear>清空序号</button>'
   +'<button class="button" type="button" data-serial-cancel>取消</button>'
   +'<button class="button primary" type="submit">保存</button>'
   +'</footer>'
   +'</form>';
  document.body.appendChild(dialog);
  const input=dialog.querySelector('[name="serialCode"]');
  const errEl=dialog.querySelector('.ec-error');
  const submitBtn=dialog.querySelector('button[type="submit"]');
  const clearBtn=dialog.querySelector('[data-serial-clear]');
  const cancelBtn=dialog.querySelector('[data-serial-cancel]');
  const closeBtn=dialog.querySelector('.modal-close-btn');
  input.value=currentCode||'';
  const close=()=>{dialog.close();dialog.remove();};
  const setError=msg=>{errEl.textContent=msg||'';errEl.hidden=!msg;};
  const saveValue=async val=>{
   submitBtn.disabled=true;clearBtn.disabled=true;cancelBtn.disabled=true;
   setError('');
   try{
    const res=await api('/api/experts/serial-numbers',{
     method:'PUT',
     body:JSON.stringify({expertId:session.expertId,serialCode:val})
    });
    const nextCode=res&&res.serialCode?res.serialCode:null;
    if(nextCode)serialCache.set(session.expertId,nextCode);
    else serialCache.delete(session.expertId);
    if(!session.isStale()){
     session.serialCode=nextCode;
     renderDetailSerialBar(session,nextCode);
    }
    for(const row of document.querySelectorAll('#contactList .expert-list-item')){
     if(row.dataset.orcid===session.expertId)applyRowSerialBadge(row,nextCode);
    }
    showStatus(nextCode?`序号已更新为 ${nextCode}`:'序号已清空','ok');
    close();
   }catch(err){
    setError(err.message||'保存失败');
    submitBtn.disabled=false;clearBtn.disabled=false;cancelBtn.disabled=false;
   }
  };
  dialog.querySelector('form').addEventListener('submit',e=>{
   e.preventDefault();
   saveValue(input.value);
  });
  clearBtn.addEventListener('click',()=>saveValue(''));
  cancelBtn.addEventListener('click',close);
  closeBtn.addEventListener('click',close);
  dialog.addEventListener('cancel',e=>{e.preventDefault();close();});
  dialog.showModal();
 }

 const afterExportMountProfile=mountExpertManualProfile;
 mountExpertManualProfile=function(root,context){
  const session=afterExportMountProfile(root,context);
  if(!session||session.delegated||!session.expertId)return session;
  const profileSec=session.host?.querySelector('.fp-profile');
  if(profileSec&&!profileSec.querySelector('[data-role="fp-serial-bar"]')){
   const bar=document.createElement('div');
   bar.className='fp-serial-bar';
   bar.setAttribute('data-role','fp-serial-bar');
   bar.innerHTML='<span class="fp-serial-label">专家序号</span><span data-serial-label class="fp-serial-empty">加载中…</span><button type="button" class="button small" data-serial-edit>编辑序号</button>';
   const nav=profileSec.querySelector('.ec-nav');
   if(nav)nav.after(bar); else profileSec.prepend(bar);
   bar.querySelector('[data-serial-edit]').addEventListener('click',()=>openSerialEditDialog(session,session.serialCode||null));
   api('/api/experts/serial-numbers/batch-query',{
    method:'POST',
    body:JSON.stringify({expertIds:[session.expertId]})
   }).then(resp=>{
    if(session.isStale())return;
    const code=(resp&&resp.serialNumbers&&resp.serialNumbers[session.expertId])||null;
    session.serialCode=code;
    renderDetailSerialBar(session,code);
   }).catch(()=>{
    if(session.isStale())return;
    renderDetailSerialBar(session,null);
   });
  }
  return session;
 };

 async function downloadExportFile(url,payload,fallbackName){
  const prefix=typeof contextPath==='string'?contextPath:'';
  const requestUrl=url.startsWith('/')?`${prefix}${url}`:url;
  const response=await fetch(requestUrl,{
   method:'POST',
   credentials:'same-origin',
   headers:{'Content-Type':'application/json'},
   body:JSON.stringify(payload)
  });
  if(!response.ok){
   let message=`导出失败 (HTTP ${response.status})`;
   const text=await response.text().catch(()=>'');
   if(text){
    try{const data=JSON.parse(text);if(data&&data.message)message=data.message;}catch(_e){message=text;}
   }
   throw new Error(message);
  }
  const cd=response.headers.get('Content-Disposition')||'';
  let fileName=fallbackName;
  const utfMatch=cd.match(/filename\*=UTF-8''([^;]+)/i);
  if(utfMatch)fileName=decodeURIComponent(utfMatch[1]);
  else{
   const plainMatch=cd.match(/filename="?([^";]+)"?/i);
   if(plainMatch)fileName=plainMatch[1];
  }
  const blob=await response.blob();
  const objectUrl=URL.createObjectURL(blob);
  const link=document.createElement('a');
  link.href=objectUrl;
  link.download=fileName;
  document.body.appendChild(link);
  link.click();
  link.remove();
  URL.revokeObjectURL(objectUrl);
 }

 function jumpToExpertFromExport(item){
  const listRow=[...document.querySelectorAll('#contactList .expert-list-item')].find(r=>r.dataset.orcid===item.expertId);
  if(listRow){listRow.click();return;}
  if(item.contactId){
   state.selectedExpertOrcid=item.expertId;
   loadContactDetail(item.contactId,beginContactDetailPresentation()).catch(err=>showStatus(err.message,'error'));
   return;
  }
  showExpertDetail({orcidId:item.expertId,displayName:item.displayName,indexLevel:item.indexLevel||'APPLICATION'},beginContactDetailPresentation());
 }

 function openExportPreflightDialog(mode,preflight,expertIds){
  const isExcel=mode==='excel';
  const missing=isExcel?(preflight.missingSerialExperts||[]):(preflight.skippedExperts||[]);
  const readyCount=isExcel?(Number(preflight.existingSerialCount||0)+Number(preflight.willAutoAssignCount||0)):Number(preflight.readyExpertCount||0);
  const dialog=document.createElement('dialog');
  dialog.className='em-upload-dialog fp-export-dialog';
  dialog.setAttribute('aria-label',isExcel?'导出 Excel 确认':'导出脱敏简历确认');
  const rowsHtml=missing.map((item,idx)=>
   `<div class="fp-export-missing-row" data-missing-idx="${idx}">`
   +'<div class="fp-export-missing-main">'
   +`<strong>${escapeHtml(item.displayName||item.expertId)}</strong>`
   +`<small>${escapeHtml(item.expertId)}</small>`
   +'</div>'
   +`<span class="fp-export-missing-reason">${escapeHtml(item.reason)}</span>`
   +'<button type="button" class="button small" data-missing-jump>去查看</button>'
   +'</div>'
  ).join('');
  dialog.innerHTML=
   '<form>'
   +`<header class="em-upload-head"><div class="em-upload-title"><h3>${isExcel?'导出 Excel 前置检查':'导出脱敏简历前置检查'}</h3>`
   +`<span class="em-upload-subtitle">已选 ${preflight.totalSelected} 人，可导出 ${readyCount} 人，以下 ${missing.length} 人信息缺失：</span></div>`
   +'<button class="modal-close-btn" type="button" aria-label="关闭">×</button></header>'
   +'<div class="em-upload-body">'
   +`<div class="fp-export-missing-list">${rowsHtml}</div>`
   +'<span class="ec-error" role="alert" hidden></span>'
   +'</div>'
   +'<footer class="em-upload-actions">'
   +'<button class="button" type="button" data-export-cancel>先去补全</button>'
   +`<button class="button primary" type="submit" ${readyCount===0?'disabled':''}>${isExcel?'忽略未有序号专家，继续导出':'忽略未就绪专家，继续导出'}</button>`
   +'</footer>'
   +'</form>';
  document.body.appendChild(dialog);
  const close=()=>{dialog.close();dialog.remove();};
  const errEl=dialog.querySelector('.ec-error');
  const submitBtn=dialog.querySelector('button[type="submit"]');
  dialog.querySelectorAll('[data-missing-jump]').forEach(btn=>{
   btn.addEventListener('click',()=>{
    const row=btn.closest('[data-missing-idx]');
    const item=missing[Number(row.dataset.missingIdx)];
    close();
    if(item)jumpToExpertFromExport(item);
   });
  });
  dialog.querySelector('[data-export-cancel]').addEventListener('click',close);
  dialog.querySelector('.modal-close-btn').addEventListener('click',close);
  dialog.addEventListener('cancel',e=>{e.preventDefault();close();});
  dialog.querySelector('form').addEventListener('submit',async e=>{
   e.preventDefault();
   submitBtn.disabled=true;
   errEl.hidden=true;
   try{
    await performExportDownload(mode,expertIds,true);
    close();
   }catch(err){
    errEl.textContent=err.message||'导出失败';
    errEl.hidden=false;
    submitBtn.disabled=readyCount===0;
   }
  });
  dialog.showModal();
 }

 async function performExportDownload(mode,expertIds,ignore){
  if(mode==='excel'){
   await downloadExportFile('/api/experts/export/excel',{expertIds,ignoreMissingSerial:ignore},'专家总表.xlsx');
   showStatus('专家总表 Excel 已导出','ok');
  }else{
   await downloadExportFile('/api/experts/export/desensitized-cv',{expertIds,ignoreIncomplete:ignore},'脱敏简历.zip');
   showStatus('脱敏简历压缩包已导出','ok');
  }
  refreshListSerialBadges();
 }

 async function startBatchExport(mode){
  if(selectedExperts.size===0){
   showStatus('请先勾选要导出的专家','warn');
   return;
  }
  const expertIds=Array.from(selectedExperts.keys());
  const btn=document.getElementById(mode==='excel'?'fpExportExcelBtn':'fpExportCvBtn');
  const prevText=btn?btn.textContent:'';
  if(btn){btn.disabled=true;btn.textContent='检查中…';}
  try{
   const preflightUrl=mode==='excel'?'/api/experts/export/excel/preflight':'/api/experts/export/desensitized-cv/preflight';
   const preflight=await api(preflightUrl,{method:'POST',body:JSON.stringify({expertIds})});
   const missing=mode==='excel'?(preflight.missingSerialExperts||[]):(preflight.skippedExperts||[]);
   if(missing.length>0){
    openExportPreflightDialog(mode,preflight,expertIds);
    return;
   }
   await performExportDownload(mode,expertIds,false);
  }finally{
   if(btn){btn.disabled=false;if(prevText)btn.textContent=prevText;}
  }
 }

 ensureExportBar();
}
