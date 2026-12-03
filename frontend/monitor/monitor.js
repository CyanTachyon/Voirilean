"use strict";
const $ = (selector) => document.querySelector(selector);
const params = new URLSearchParams(location.search);
let range = ["1h","5h","1d","3d"].includes(params.get("range")) ? params.get("range") : "1h";
let selected = params.get("server") || "central";
let snapshot = null, pending = false, failed = false;
const NS = "http://www.w3.org/2000/svg";
const COLORS = ["#4b82ef", "#27ad97"];
const metrics = [
  {key:"cpu",label:"CPU 使用率",unit:"%", title:"CPU 使用率"},
  {key:"memory",label:"内存使用率",unit:"%",title:"内存使用率"},
  {key:"disk",label:"磁盘使用率",unit:"%",title:"磁盘使用率"},
  {key:"rx",label:"网络流量",unit:"",title:"网络流量",network:true}
];
function el(tag,cls,text) { const x=document.createElement(tag);if(cls)x.className=cls;if(text!==undefined)x.textContent=text;return x; }
function svg(tag,attrs={}) { const x=document.createElementNS(NS,tag);for(const [k,v] of Object.entries(attrs))x.setAttribute(k,String(v));return x; }
function valid(v) { return typeof v==="number" && Number.isFinite(v); }
function pct(v) { return valid(v)?v.toFixed(2):"—"; }
function bytes(v) { if(!valid(v))return "—";const u=["B","KiB","MiB","GiB","TiB"];let i=0;while(v>=1024&&i<u.length-1){v/=1024;i++;}return v.toFixed(i?1:0)+" "+u[i]; }
function rate(v) { return valid(v)?bytes(v)+"/s":"—"; }
function date(t,full=false) { return new Intl.DateTimeFormat("zh-CN",full?{month:"2-digit",day:"2-digit",hour:"2-digit",minute:"2-digit",second:"2-digit",hour12:false}:{hour:"2-digit",minute:"2-digit",hour12:false}).format(new Date(t*1000)); }
function stale(node) { return failed || !node.online || Date.now()/1000-node.sampled_at>45; }
function value(node,key) { return stale(node)?null:node.current[key]; }
function status(node) {
  if (!node.enabled) return ["已停用","disabled"];
  if (stale(node)) return ["离线 / 无新采样","offline"];
  return [node.role==="formal_executor"?"在线 · 正式验收":"在线 · 已启用",""];
}
function updateURL() { const p=new URLSearchParams({server:selected,range});history.replaceState(null,"","/monitor?"+p); }
function selectRange(next) {
  range=next;updateURL();buttons();
  const summary=$(".traffic-totals");
  if(summary)summary.replaceWith(networkTotals(snapshot?.nodes?.find(node=>node.id===selected)||{}));
  load();
}
function buttons() { document.querySelectorAll("[data-range]").forEach(b=>b.setAttribute("aria-pressed",String(b.dataset.range===range))); }
function drawLine(plot,points,keys,start,end,ymax,width,height,pad) {
  const x=t=>pad.left+(t-start)/(end-start)*(width-pad.left-pad.right);
  const y=v=>height-pad.bottom-v/ymax*(height-pad.top-pad.bottom);
  keys.forEach((key,i)=>{
    let d="",open=false;
    for(const p of points) {
      if(!valid(p[key])){open=false;continue;}
      d+=(open?"L":"M")+x(p.t).toFixed(2)+","+y(p[key]).toFixed(2);open=true;
    }
    plot.append(svg("path",{d,stroke:COLORS[i],class:"series",fill:"none"}));
    // A single real sample remains visible, without inventing older history.
    const good=points.filter(p=>valid(p[key]));
    if(good.length===1)plot.append(svg("circle",{cx:x(good[0].t),cy:y(good[0][key]),r:2.3,fill:COLORS[i]}));
  });
}
function spark(node,metric) {
  const chart=svg("svg",{viewBox:"0 0 250 34",preserveAspectRatio:"none",class:"spark","aria-hidden":"true"});
  const keys=metric.network?["rx","tx"]:[metric.key];
  const points=node.history;
  const ymax=metric.network?Math.max(1,...points.flatMap(p=>keys.map(k=>p[k]||0))):100;
  drawLine(chart,points,keys,snapshot.now-({ "1h":3600,"5h":18000,"1d":86400,"3d":259200 }[range]),snapshot.now,ymax,250,34,{left:0,right:0,top:2,bottom:2});
  return chart;
}
const RANGE_NAMES = {"1h":"1 小时","5h":"5 小时","1d":"1 天","3d":"3 天"};
function networkTotals(node) {
  const summary=el("div","traffic-totals");
  const matched=snapshot?.range===range,totals=matched?node.network_totals:null;
  const available=totals && valid(totals.total_bytes);
  const heading=el("div","traffic-total-heading");
  heading.append(el("span","","所选 "+RANGE_NAMES[range]+"累计"),
    el("small","muted",!matched?"正在更新":!available?"等待流量采样":totals.partial?"记录不完整 · 采样估算":totals.estimated?"采样估算":"采样累计"));
  summary.append(heading);
  const values=el("div","traffic-total-values");
  for(const [key,label] of [["total_bytes","合计"],["rx_bytes","↓ 入站"],["tx_bytes","↑ 出站"]]){
    const item=el("div");item.append(el("span","",label),el("strong","",available?bytes(totals[key]):"—"));values.append(item);
  }
  summary.append(values);
  if(available && totals.partial){
    const covered=Math.max(0,Math.min(totals.period_seconds,totals.covered_seconds));
    summary.append(el("small","muted","已覆盖 "+(covered/3600>=1?(covered/3600).toFixed(1)+" 小时":Math.floor(covered/60)+" 分钟")+"；无记录时段未计入"));
  }
  return summary;
}

const CREDIT_STATES = {normal:"积分可用",throttled:"积分耗尽 · 已限速到 40% 基准",bursting:"积分耗尽 · 仍在突发",exhausted:"积分耗尽",unknown:"等待积分采样"};
function creditState(credit) { return CREDIT_STATES[credit?.state]||"—"; }
function count(v,digits=0) { return valid(v)?v.toLocaleString("zh-CN",{minimumFractionDigits:digits,maximumFractionDigits:digits}):"—"; }
function creditValue(v) { return valid(v)?count(v,2):"—"; }
function creditSource(credit) {
  if(credit.source==="manual" && credit.anchor) return "以 "+creditValue(credit.anchor.balance)+" 为基准（"+date(credit.anchor.at,true)+"）继续累计";
  return "按 15 秒 CPU 采样本地累计，未手动校正";
}
function creditCard(node) {
  const credit=node.credit,card=el("article","metric credit");
  card.append(el("div","metric-label","CPU 积分 · 本地估算"));
  const value=el("div","metric-value",creditValue(credit));value.append(el("small","","积分"));card.append(value);
  const foot=credit.balance===null?"首次采样后开始累计":creditState(credit)+" · "+creditSource(credit);
  card.append(el("div","metric-foot",stale(node)?"最后估算："+(credit.updated?date(credit.updated,true):"等待采样"):foot));
  const chart=svg("svg",{viewBox:"0 0 250 34",preserveAspectRatio:"none",class:"spark","aria-hidden":"true"});
  drawLine(chart,credit.history.map(p=>({t:p.t,balance:p.balance})),["balance"],
    snapshot.now-({"1h":3600,"5h":18000,"1d":86400,"3d":259200}[range]),snapshot.now,
    credit.max_credits,250,34,{left:0,right:0,top:2,bottom:2});
  card.append(chart);
  return card;
}
function creditStats(credit) {
  const box=el("div","credit-stats");
  const items=[["当前积分余额",creditValue(credit.balance)+" 积分"],["数值来源",credit.source==="manual"?"手动校正基准":"本地估算"],
    ["实例规格",credit.instance_type],["CPU 基准性能",count(credit.baseline_percent,0)+"%"],
    ["每小时获得",creditValue(credit.credits_per_hour)+" 积分"],["积分上限",count(credit.max_credits,0)+" 积分"],
    ["当前净变化",credit.net_per_hour===null?"—":(credit.net_per_hour>=0?"+":"")+count(credit.net_per_hour,2)+" / 小时"],
    ["满载续航",credit.full_load_hours===null?"—":count(credit.full_load_hours,2)+" 小时"],
    ["状态",creditState(credit)]];
  for(const [label,text] of items) {
    const cell=el("div");cell.append(el("span","",label),el("strong","",text));box.append(cell);
  }
  return box;
}
// Manual correction: the only write in the monitor. Editing pauses auto-refresh so
// a re-render cannot replace the input mid-typing.
let creditDraft = null;
function creditAnchor(credit) {
  const box=el("div","credit-anchor");
  if(!creditDraft) {
    const open=el("button","link-button","校正当前积分");
    open.type="button";
    open.addEventListener("click",()=>{creditDraft={value:credit.balance===null?"":String(credit.balance),error:"",busy:false};render();});
    box.append(open);
    return box;
  }
  const form=el("form","anchor-form");
  form.setAttribute("aria-label","手动校正 CPU 积分余额");
  const label=el("label","anchor-label","当前积分");
  const input=el("input","anchor-input");
  input.type="number";input.step="0.01";input.min="0";input.max=String(credit.max_credits);
  input.value=creditDraft.value;input.setAttribute("inputmode","decimal");
  input.addEventListener("input",()=>{creditDraft.value=input.value;});
  label.append(input);
  const save=el("button","primary-button",creditDraft.busy?"保存中…":"保存");
  save.type="submit";save.disabled=creditDraft.busy;
  const cancel=el("button","link-button","取消");
  cancel.type="button";
  cancel.addEventListener("click",()=>{creditDraft=null;render();});
  form.append(label,save,cancel);
  form.addEventListener("submit",async event=>{
    event.preventDefault();
    const value=Number(creditDraft?.value);
    if(!Number.isFinite(value)||value<0||value>credit.max_credits) {
      creditDraft={...creditDraft,error:"请输入 0 到 "+count(credit.max_credits)+" 之间的数值"};
      render();return;
    }
    creditDraft={...creditDraft,busy:true,error:""};render();
    try {
      box.append(el("p","anchor-hint","已移除云积分校正，当前监控仅展示真实节点硬件与工作负载指标。"));
      creditDraft=null;render();load();
    } catch(error) {
      if(!creditDraft)return;
      creditDraft={...creditDraft,busy:false,error:"校正失败："+(error.message||"请稍后重试")};render();
    }
  });
  box.append(form);
  if(creditDraft.error)box.append(el("p","anchor-error",creditDraft.error));
  box.append(el("p","anchor-hint","输入阿里云控制台的当前积分余额；之后从该值继续累计（仍为本地估算）。"));
  return box;
}
function creditChart(node) {
  const credit=node.credit;
  const card=el("article","chart credit-chart");
  const heading=el("div","chart-heading");
  heading.append(el("h3","","CPU 积分余额 "),el("strong","credit-now",creditValue(credit.balance)+" 积分"),
    el("span","chart-period","周期："+snapshot.bucket+" 秒 · 当前值/平均值"));
  card.append(heading);
  const legend=el("div","legend");legend.append(el("span","","估算余额"));card.append(legend);
  const W=600,H=230,pad={left:57,right:10,top:22,bottom:30};
  const start=snapshot.now-({"1h":3600,"5h":18000,"1d":86400,"3d":259200}[range]),end=snapshot.now;
  const max=credit.max_credits,points=credit.history.map(p=>({t:p.t,balance:p.balance,cpu:p.cpu}));
  const plot=svg("svg",{viewBox:"0 0 "+W+" "+H,role:"img","aria-label":node.label+" CPU 积分余额历史折线图",class:"plot"});
  for(let i=0;i<=4;i++) {
    const v=max*i/4,y=H-pad.bottom-i/4*(H-pad.top-pad.bottom);
    plot.append(svg("line",{x1:pad.left,x2:W-pad.right,y1:y,y2:y,class:"grid"}));
    const label=svg("text",{x:pad.left-10,y:y+4,"text-anchor":"end"});label.textContent=count(v);plot.append(label);
  }
  for(let i=0;i<=4;i++) {
    const t=start+(end-start)*i/4,x=pad.left+i/4*(W-pad.left-pad.right);
    const label=svg("text",{x,y:H-7,"text-anchor":i===0?"start":i===4?"end":"middle"});
    label.textContent=range==="3d"?date(t,true).slice(0,-3):date(t);plot.append(label);
  }
  drawLine(plot,points,["balance"],start,end,max,W,H,pad);
  const cross=svg("line",{x1:0,x2:0,y1:pad.top,y2:H-pad.bottom,stroke:"#b7c5da","stroke-dasharray":"3 3",visibility:"hidden"});plot.append(cross);
  const tooltip=el("div","tooltip");
  plot.addEventListener("pointermove",e=>{
    if(!points.length)return;
    const r=plot.getBoundingClientRect(),x=(e.clientX-r.left)/r.width*W;
    if(x<pad.left||x>W-pad.right)return;
    const target=start+(x-pad.left)/(W-pad.left-pad.right)*(end-start);
    const point=points.reduce((a,b)=>Math.abs(a.t-target)<Math.abs(b.t-target)?a:b);
    if(Math.abs(point.t-target)>snapshot.bucket*1.6){tooltip.classList.remove("visible");cross.setAttribute("visibility","hidden");return;}
    tooltip.textContent=date(point.t,true)+"\n余额 "+(valid(point.balance)?creditValue(point.balance)+" 积分":"无记录")+
      "\nCPU "+(valid(point.cpu)?pct(point.cpu)+"%":"无记录");
    tooltip.classList.add("visible");
    const px=pad.left+(point.t-start)/(end-start)*(W-pad.left-pad.right);
    cross.setAttribute("x1",px);cross.setAttribute("x2",px);cross.setAttribute("visibility","visible");
  });
  plot.addEventListener("pointerleave",()=>{tooltip.classList.remove("visible");cross.setAttribute("visibility","hidden");});
  card.append(plot,tooltip,creditStats(credit),creditAnchor(credit));
  card.append(el("p","credit-note","积分余额按本机 15 秒 CPU 采样估算（基准 40% 收支平衡，满载每小时净消耗 "+count(credit.vcpus*60-credit.credits_per_hour)+" 积分）；阿里云以物理机侧采集为准，数值可能略有差异。性能约束模式下积分耗尽会被限速到 40% 基准；若积分耗尽但 CPU 仍高于基准，则实例处于无性能约束模式或积分透支，实际余额以控制台为准。"));
  if(!points.some(p=>valid(p.balance)))card.append(el("div","chart-empty","等待积分采样 · 启用后从已有 CPU 历史回放"));
  return card;
}

function chart(node,metric) {
  const card=el("article","chart"+(metric.network?" network-chart":""));
  const heading=el("div","chart-heading");heading.append(el("h3","",metric.title),el("span","chart-period","周期："+snapshot.bucket+" 秒 · 平均值"));card.append(heading);
  const legend=el("div","legend");legend.append(el("span","",metric.network?"入站":"系统"+metric.title));if(metric.network)legend.append(el("span","green","出站"));card.append(legend);
  if(metric.network)card.append(networkTotals(node));
  const W=600,H=230,pad={left:57,right:10,top:22,bottom:30};
  const start=snapshot.now-({"1h":3600,"5h":18000,"1d":86400,"3d":259200}[range]),end=snapshot.now;
  const keys=metric.network?["rx","tx"]:[metric.key],points=node.history;
  const max=metric.network?Math.max(1024,...points.flatMap(p=>keys.map(k=>p[k]||0)))*1.12:100;
  const plot=svg("svg",{viewBox:"0 0 "+W+" "+H,role:"img","aria-label":node.label+" "+metric.title+" 历史折线图",class:"plot"});
  for(let i=0;i<=4;i++){
    const v=max*i/4,y=H-pad.bottom-i/4*(H-pad.top-pad.bottom);
    plot.append(svg("line",{x1:pad.left,x2:W-pad.right,y1:y,y2:y,class:"grid"}));
    const label=svg("text",{x:pad.left-10,y:y+4,"text-anchor":"end"});label.textContent=metric.network?bytes(v)+"/s":v.toFixed(0)+"%";plot.append(label);
  }
  for(let i=0;i<=4;i++){
    const t=start+(end-start)*i/4,x=pad.left+i/4*(W-pad.left-pad.right);
    const label=svg("text",{x,y:H-7,"text-anchor":i===0?"start":i===4?"end":"middle"});
    label.textContent=range==="3d"?date(t,true).slice(0,-3):date(t);plot.append(label);
  }
  drawLine(plot,points,keys,start,end,max,W,H,pad);
  const cross=svg("line",{x1:0,x2:0,y1:pad.top,y2:H-pad.bottom,stroke:"#b7c5da","stroke-dasharray":"3 3",visibility:"hidden"});plot.append(cross);
  const tooltip=el("div","tooltip");
  plot.addEventListener("pointermove",e=>{
    if(!points.length)return;
    const r=plot.getBoundingClientRect(),x=(e.clientX-r.left)/r.width*W;
    if(x<pad.left||x>W-pad.right)return;
    const target=start+(x-pad.left)/(W-pad.left-pad.right)*(end-start);
    const point=points.reduce((a,b)=>Math.abs(a.t-target)<Math.abs(b.t-target)?a:b);
    if(Math.abs(point.t-target)>snapshot.bucket*1.6){tooltip.classList.remove("visible");cross.setAttribute("visibility","hidden");return;}
    tooltip.textContent=date(point.t,true)+"\n"+keys.map((k,i)=>(metric.network?(i?"出站 ":"入站 "):"")+(!valid(point[k])?"无采样":metric.network?rate(point[k]):pct(point[k])+"%")).join("\n");
    tooltip.classList.add("visible");
    const px=pad.left+(point.t-start)/(end-start)*(W-pad.left-pad.right);
    cross.setAttribute("x1",px);cross.setAttribute("x2",px);cross.setAttribute("visibility","visible");
  });
  plot.addEventListener("pointerleave",()=>{tooltip.classList.remove("visible");cross.setAttribute("visibility","hidden");});
  card.append(plot,tooltip);
  if(!points.some(p=>keys.some(k=>valid(p[k]))))card.append(el("div","chart-empty","等待采样 · 历史数据从启用监控时开始积累"));
  return card;
}
const JOB_NAMES = {queued:"排队",launching:"启动中",running:"计算中",attention:"自动核对",passed:"诊断通过",failed:"需修正",resource_failed:"资源失败",cancelled:"已取消",stale:"版本不符"};
const ACTIVE_JOBS = new Set(["queued","launching","running","attention"]);
const CURRENT_SESSIONS = new Set(["claimed","review"]);
const HELD_SESSIONS = new Set(["claimed","review","validation_failed","conflict","retained","setup_failed"]);
const TASK_STEPS = ["实现","诊断","正式验收","集成"];
function taskProgress(session,job) {
  // Heuristic workflow estimates, not measurements of mathematical proof completion.
  if(session?.state==="integrated" && /^[a-f0-9]{40}$/.test(session.commit||""))
    return {step:3,percent:100,label:"已正式集成",complete:true};
  if(session?.state==="review" || session?.finish_job){
    const percent={"candidate":70,"build-admission":70,"full-build":80,"axiom-audit":90,"release-checks":97}[session.phase]??70;
    return {step:2,percent,label:session.phase_label||"正式验收中"};
  }
  if(session && ["retained","conflict","setup_failed","validation_failed"].includes(session.state))
    return {step:session.state==="validation_failed"?2:0,percent:session.state==="setup_failed"?0:session.state==="validation_failed"?65:20,label:session.phase_label||session.state,paused:true};
  if(job && ACTIVE_JOBS.has(job.state))
    return {step:1,percent:{queued:35,launching:40,running:50,attention:40}[job.state],label:JOB_NAMES[job.state],paused:job.state==="attention"};
  if(job?.state==="passed")return {step:1,percent:65,label:"诊断通过 · 待审阅与正式验收",paused:true};
  if(job)return {step:0,percent:20,label:"实现与修正 · "+(JOB_NAMES[job.state]||job.state),paused:true};
  return {step:0,percent:20,label:session?.phase_label||"实现与局部诊断"};
}
function progressBar(progress,task) {
  const percent=progress.complete?100:Math.max(0,Math.min(99,Math.round(progress.percent??0)));
  const box=el("div","task-progress"+(progress.paused?" paused":"")+(progress.complete?" complete":""));
  const caption=el("div","progress-caption");
  caption.append(el("span","",progress.label),el("strong","progress-percent",progress.complete?"100% · 已提交":"约 "+percent+"% · 估算"));
  const track=el("div","progress-track");
  track.setAttribute("role","progressbar");track.setAttribute("aria-label",task+" 任务进度估算");
  track.setAttribute("aria-valuemin","0");track.setAttribute("aria-valuemax","100");track.setAttribute("aria-valuenow",String(percent));
  track.setAttribute("aria-valuetext",progress.label+"；"+(progress.complete?"100%，已正式集成":"约 "+percent+"%，按流程阶段估算"));
  const fill=el("span","progress-fill");fill.style.width=percent+"%";fill.setAttribute("aria-hidden","true");track.append(fill);
  const labels=el("div","progress-steps");labels.setAttribute("aria-hidden","true");
  TASK_STEPS.forEach((name,index)=>labels.append(el("span",index===progress.step?"current":"",name)));
  box.append(caption,track,labels);return box;
}
function taskOwner(author) {
  const name=typeof author==="string" && author.trim()?author.trim():"未记录";
  return el("small","muted task-owner","负责人："+name);
}
function renderOperations(node) {
  const operations=snapshot?.operations;
  const panel=$("#operations"),jobs=$("#node-jobs"),sources=$("#source-tasks");
  panel.replaceChildren();jobs.replaceChildren(el("h3","","关联任务与诊断"));
  sources.replaceChildren(el("h3","","源码任务 · 未分配执行节点"));
  if(!operations){
    for(const section of [panel,jobs,sources])section.append(el("p","muted","任务关联数据暂不可用"));
    return;
  }
  panel.append(el("strong","",operations.policy.label),
    el("span","muted"," · "+(operations.policy.mode==="normal"?"优先反馈速度":"优先并发吞吐")+" · 手动切换，运行中任务保持原预算"));
  const link=el("a","","查看切换方法 ↗");link.href="/?task=P00aq";panel.append(link);
  const allJobs=operations.jobs||[],sessions=operations.sessions||[];
  const sessionById=new Map(sessions.map(session=>[session.id,session]));
  const executing=job=>["running","launching","attention"].includes(job.state);
  const rank=job=>({running:0,launching:1,attention:2,queued:3}[job.state]??4);
  const sortJobs=(a,b)=>rank(a)-rank(b)||(b.sequence||0)-(a.sequence||0);
  const related=allJobs.filter(job=>job.node===node?.id).sort(sortJobs);
  const held=sessions.filter(s=>HELD_SESSIONS.has(s.state)).sort((a,b)=>
    Number(CURRENT_SESSIONS.has(b.state))-Number(CURRENT_SESSIONS.has(a.state))||(b.updated||"").localeCompare(a.updated||""));
  const represented=new Set(),sourceSessions=new Set();
  let activeCount=0;
  const formalExecutor = node.role==="formal_executor";
  if (formalExecutor) {
    const link=el("a","muted execution-note","查看中央正式验收队列");
    link.href="?server=central&range="+encodeURIComponent(range);
    jobs.append(link);
  } else jobs.append(el("p","muted execution-note","仅显示分配给 "+node.id+" 的诊断任务；高亮表示计算、启动或待核对占用。正式验收在中央显示最近阶段。"));
  sources.append(el("p","muted execution-note","以下任务尚未分配诊断节点，可能正在实现、等待诊断或需要修正；不计为中央服务器执行。"));
  function jobDetails(row,job) {
    row.append(el("code","",job.path||job.kind),el("p","",job.next_action||""),
      el("small","muted",job.id.slice(0,12)+" · 尝试 "+((job.attempt||0)+1)+" · 源码 "+(job.source_key||"").slice(0,12)));
  }
  function taskRow(session,localJobs,mode) {
    const current=localJobs.some(executing)||(mode==="formal" && session.finish_state==="running"),selectedJob=localJobs.find(job=>params.get("job")===job.id);
    const primary=localJobs.find(executing)||localJobs[0];
    const latest=allJobs.filter(job=>job.session===session.id).sort((a,b)=>(b.sequence||0)-(a.sequence||0))[0];
    const row=el("article","linked-job task-card source-task"+(current?" current-task":mode==="node"?" waiting-task":CURRENT_SESSIONS.has(session.state)?"":" paused-task")+(selectedJob?" selected":""));
    row.dataset.session=session.id;
    if(primary)row.dataset.job=primary.id;
    if(current){row.setAttribute("aria-current","true");activeCount++;}
    const heading=el("div","task-heading"),task=el("a","",session.task);
    task.href="/?task="+encodeURIComponent(session.task)+(selectedJob?"&job="+encodeURIComponent(selectedJob.id):"");
    const label=current?"当前任务 · "+node.id+" 诊断":mode==="node"?"诊断排队 · "+node.id:mode==="formal"?"中央正式验收 · 阶段记录":CURRENT_SESSIONS.has(session.state)?"源码任务 · 未分配执行节点":"需处理 / 已保留 · 未分配执行节点";
    heading.append(task,el("span",current?"task-badge":"source-badge",label));row.append(heading);
    if(session.title)row.append(el("p","task-title",session.title));
    row.append(taskOwner(session.author));
    if(mode==="source"){
      const pending=allJobs.filter(job=>job.session===session.id && ACTIVE_JOBS.has(job.state) && !job.node);
      if(pending.length)row.append(el("p","muted execution-location","诊断排队 · 等待分配节点"));
    }
    row.append(progressBar(taskProgress(mode==="node"?null:session,primary||latest),session.task),el("p","",session.next_action||""));
    if(mode==="formal" && session.finish_job)row.append(el("small","muted","验收请求 "+session.finish_job.slice(0,12)+(session.queue_position?" · 队列位置 "+session.queue_position:"")));
    if(mode==="formal" && session.validation_updated_at)row.append(el("small","muted","日志更新 "+new Date(session.validation_updated_at).toLocaleTimeString("zh-CN",{hour12:false})+" · "+(session.validation_bytes||0).toLocaleString()+" 字节"));
    if(mode==="formal" && session.progress_line)row.append(el("code","",session.progress_line));
    if(mode!=="node" && session.validation_log)row.append(el("code","",session.validation_log));
    for(const job of localJobs){
      const detail=el("div","task-diagnostic");detail.dataset.job=job.id;
      jobDetails(detail,job);row.append(detail);represented.add(job.id);
    }
    return row;
  }
  // Full task cards follow the assigned diagnostic node, not the central source repository.
  for(const session of held){
    const assigned=allJobs.filter(job=>job.session===session.id && ACTIVE_JOBS.has(job.state) && job.node);
    const local=assigned.filter(job=>job.node===node?.id).sort(sortJobs);
    if(local.length)jobs.append(taskRow(session,local,"node"));
    else if(node?.id==="central" && (session.state==="review" || session.finish_job))jobs.append(taskRow(session,[],"formal"));
    if(!assigned.length && session.state!=="review" && !session.finish_job){
      sources.append(taskRow(session,[],"source"));sourceSessions.add(session.id);
    }
  }
  function jobRow(job,current) {
    const row=el("article","linked-job"+(current?" task-card current-task":ACTIVE_JOBS.has(job.state)?" task-card waiting-task":"")+(params.get("job")===job.id?" selected":""));
    row.dataset.job=job.id;
    if(current){row.setAttribute("aria-current","true");activeCount++;}
    const session=sessionById.get(job.session);
    const heading=el("div","task-heading"),task=el("a","",job.task||"任务");
    task.href="/?task="+encodeURIComponent(job.task||"")+"&job="+encodeURIComponent(job.id);
    heading.append(task,el("span",current?"task-badge":"source-badge",(current?"当前诊断 · ":"")+(JOB_NAMES[job.state]||job.state)));row.append(heading);
    if(session?.title)row.append(el("p","task-title",session.title));
    row.append(taskOwner(session?.author));
    if(ACTIVE_JOBS.has(job.state))row.append(progressBar(taskProgress(null,job),job.task||"诊断"));
    jobDetails(row,job);return row;
  }
  const remaining=related.filter(job=>!represented.has(job.id));
  remaining.filter(job=>ACTIVE_JOBS.has(job.state)).forEach(job=>jobs.append(jobRow(job,executing(job))));
  if(!activeCount && !formalExecutor)jobs.append(el("p","muted current-empty","没有观测到正在执行的诊断；排队不占用诊断槽，正式验收显示最近阶段。"));
  const history=remaining.filter(job=>!ACTIVE_JOBS.has(job.state));
  if(history.length){
    jobs.append(el("h4","history-heading","最近诊断"));
    const selectedHistory=history.find(job=>job.id===params.get("job"));
    const visible=history.slice(0,12);
    if(selectedHistory && !visible.includes(selectedHistory))visible.push(selectedHistory);
    visible.forEach(job=>jobs.append(jobRow(job,false)));
  }
  const unassigned=allJobs.filter(job=>!job.node && ACTIVE_JOBS.has(job.state) && !sourceSessions.has(job.session));
  unassigned.forEach(job=>sources.append(jobRow(job,false)));
  if(!sourceSessions.size && !unassigned.length)sources.append(el("p","muted source-empty","没有未分配执行节点的源码任务。"));
  jobs.append(el("small","muted","百分比为按流程阶段估算的任务进度，可随重试回退；诊断通过覆盖冻结输入，100% 以 integrated 与 commit 为准。"));
}

function render() {
  if(!snapshot)return;
  $("#fleet-count").textContent=String(snapshot.nodes.length);
  $("#fleet-summary").textContent=snapshot.nodes.filter(n=>!stale(n)).length+" 台在线 / "+snapshot.nodes.filter(n=>n.enabled).length+" 台已启用";
  $("#fleet").replaceChildren();
  for(const n of snapshot.nodes) {
    const card=el("button","node"+(n.id===selected?" selected":"")+(stale(n)?" stale":""));card.type="button";card.setAttribute("aria-pressed",String(n.id===selected));
    const heading=el("div","node-title"),[label,cls]=status(n);heading.append(el("strong","",n.label),el("span","status "+cls,label));card.append(heading,el("div","ip",n.ip));
    const mini=el("div","mini-metrics");
    for(const m of metrics){const cell=el("div"),rx=value(n,"rx"),tx=value(n,"tx");cell.append(el("span","",m.network?"网络 ↑↓":m.label.replace("使用率","")),el("strong",m.network?"summary-net":"",m.network?rate(valid(rx)&&valid(tx)?rx+tx:null):pct(value(n,m.key))+"%"));if(m.network)cell.title="入站 "+rate(rx)+" / 出站 "+rate(tx);mini.append(cell);}
    card.append(mini);
    const executing=(snapshot.operations?.jobs||[]).filter(job=>job.node===n.id && ["running","launching","attention"].includes(job.state)).length;
    const finishing=n.id==="central"?(snapshot.operations?.finish_queue ?? (snapshot.operations?.sessions||[]).filter(session=>session.state==="review").length):0;
    const workload=n.role==="formal_executor"?"正式构建与公理审计":"诊断 "+executing+" 个"+(finishing?" · 正式验收流程 "+finishing+" 个":"");
    card.append(el("small","muted node-workload",workload));
    card.addEventListener("click",()=>{selected=n.id;updateURL();render();});$("#fleet").append(card);
  }
  let node=snapshot.nodes.find(n=>n.id===selected);
  if(!node){node=snapshot.nodes[0];if(node){selected=node.id;updateURL();}}
  if(!node){$("#metrics").replaceChildren();$("#charts").replaceChildren();return;}
  renderOperations(node);
  $("#selected-name").textContent=node.label;
  $("#selected-meta").textContent=node.ip+(node.hostname?" · "+node.hostname:"")+(node.addresses.length?" · 网卡 IP "+node.addresses.join(", "):"");
  $("#metrics").replaceChildren();
  for(const m of metrics) {
    const card=el("article","metric"),v=value(node,m.key);
    card.append(el("div","metric-label",m.label+(m.network?" · 入站":"")));
    const number=el("div","metric-value",m.network?(valid(v)?bytes(v):"—"):pct(v));number.append(el("small","",m.network?"/s":"%"));card.append(number);
    const c=node.capacity;
    const foot=m.key==="cpu"?(c.cpus||"—")+" 个逻辑核心":m.key==="memory"?bytes(c.memory_total-c.memory_available)+" / "+bytes(c.memory_total):m.key==="disk"?bytes(c.disk_used)+" / "+bytes(c.disk_total):"↑ 出站 "+rate(value(node,"tx"));
    card.append(el("div","metric-foot",stale(node)?"最后在线："+(node.last_seen?date(node.last_seen,true):"等待采样"):foot),spark(node,m));$("#metrics").append(card);
  }
  if(node.local&&node.credit)$("#metrics").append(creditCard(node));
  const charts=metrics.map(m=>chart(node,m));
  if(node.local&&node.credit)charts.push(creditChart(node));
  $("#charts").replaceChildren(...charts);
  $("#updated").textContent="更新于 "+date(snapshot.now)+" · 15 秒刷新";
  $("#live").textContent=failed?"连接中断":Date.now()/1000-snapshot.now>45?"数据已过期":"实时更新";
  $("#live").classList.toggle("stale",failed || Date.now()/1000-snapshot.now>45);
}
async function load() {
  if(pending)return;
  const requestedRange=range;pending=true;$("#refresh").disabled=true;
  try {
    const response=await fetch("/api/monitor?range="+requestedRange,{cache:"no-store",signal:AbortSignal.timeout(25000)});
    if(!response.ok)throw new Error("HTTP "+response.status);
    const raw=await response.json();
    const data=(raw && typeof raw==="object" && "data" in raw && "code" in raw)?raw.data:raw;
    if(range!==requestedRange)return;
    snapshot=data;failed=false;$("#notice").hidden=true;render();
  } catch(error) {
    failed=true;$("#notice").hidden=false;$("#notice").textContent="暂时无法更新监控数据，15 秒后自动重试。历史记录仍可查看，实时数值已标为不可用。";render();
    $("#live").textContent="连接中断";$("#live").classList.add("stale");
  } finally {
    pending=false;$("#refresh").disabled=false;
    if(range!==requestedRange)load();
  }
}
document.querySelectorAll("[data-range]").forEach(b=>b.addEventListener("click",()=>selectRange(b.dataset.range)));
$("#refresh").addEventListener("click",load);
buttons();load();setInterval(load,15000);
document.addEventListener("visibilitychange",()=>{if(!document.hidden)load();});
