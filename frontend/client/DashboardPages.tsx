import { useEffect, useMemo, useRef, useState } from "react";
import type { OperationsSnapshot } from "./schema";
import { apiFetch } from "./api";
import { clockTime, duration } from "./QueueMetrics";
import { Activity, BarChart3, Cpu, Layers3, Server, Shield, Users } from "lucide-react";

export const pages = [
  { id: "project", title: "项目情况", icon: Layers3 },
  { id: "operations", title: "任务与计算", icon: Activity },
  { id: "people", title: "协作者榜单", icon: Users },
  { id: "servers", title: "服务器监控", icon: Server },
  { id: "performance", title: "性能监控", icon: BarChart3 },
  { id: "workers", title: "计算节点", icon: Cpu },
  { id: "admin", title: "系统管理", icon: Shield },
] as const;
export type Page = typeof pages[number]["id"];
export function currentPage(): Page {
  const id = new URLSearchParams(location.search).get("view");
  return pages.find(page => page.id === id)?.id || "project";
}
export function pageURL(page:Page) { return page === "project" ? "/" : "/?view="+page; }

const ranges = {"1h": ["1 小时",3600], "5h": ["5 小时",18000], "1d": ["1 天",86400], "3d": ["3 天",259200]} as const;
type Range = keyof typeof ranges;
type Field = "cpu"|"memory"|"disk"|"rx"|"tx"|"balance"|"projectRx"|"projectTx";
type ProjectTraffic = {
  now:number; seconds:number; bucket:number; current:[number,number]|null;
  history:[number,number,number][]; rx_bytes:number|null; tx_bytes:number|null;
  packet_seconds:number; tunnel_seconds:number;
};
type Point = {t:number} & Partial<Record<Field,number|null>>;
type Credit = {balance:number|null;max_credits:number;baseline_percent:number;credits_per_hour:number;net_per_hour:number|null;full_load_hours:number|null;instance_type:string;state:string;source:string;updated:number|null;anchor?:{balance:number;at:number}|null;history:Point[]};
type Host = {id:string;label:string;ip:string;hostname?:string;addresses?:string[];enabled:boolean;online:boolean;role?:string;local:boolean;last_seen:number|null;sampled_at:number|null;current:Partial<Record<Field,number|null>>;history:Point[];capacity:Record<string,number|null>;credit?:Credit;network_totals?:{rx_bytes:number;tx_bytes:number;total_bytes:number;partial:boolean;estimated:boolean;period_seconds:number;covered_seconds:number}};
type Job = OperationsSnapshot["jobs"][number] & {sequence?:number};
type Session = OperationsSnapshot["sessions"][number] & {title?:string;author?:string;updated?:string};
type MonitorOps = Omit<OperationsSnapshot,"jobs"|"sessions"> & {jobs:Job[];sessions:Session[]};
type Telemetry = {now:number;range:Range;bucket:number;nodes:Host[];operations:MonitorOps|null};
const fields = [["cpu","CPU 使用率"],["memory","内存使用率"],["disk","磁盘使用率"],["rx","网络流量"]] as const;
const valid=(v:unknown):v is number=>typeof v==="number"&&Number.isFinite(v);
const number=(v:unknown,digits=1)=>valid(v)?v.toLocaleString("zh-CN",{maximumFractionDigits:digits}):"—";
function bytes(v:unknown){
  if(!valid(v))return "—";
  const units=["B","KiB","MiB","GiB","TiB"];
  let val=v,index=0;
  while(val>=1024&&index<units.length-1){val/=1024;index++;}
  return number(val,index?1:0)+" "+units[index];
}
const fmt=(v:unknown,key:Field)=>!valid(v)?"—":["rx","tx","projectRx","projectTx"].includes(key)?bytes(v)+"/s":key==="balance"?number(v,2):number(v,2)+"%";
const colors=["#82d3b2","#88b9ef","#ffc478","#f29ac0"];
const projectSeries=(key:Field)=>key==="projectRx"||key==="projectTx";
const seriesNames:Record<Field,string>={rx:"↓ 入站",tx:"↑ 出站",projectRx:"↓ 项目入站",projectTx:"↑ 项目出站",cpu:"CPU",disk:"磁盘",memory:"内存",balance:"估算余额"};
function geometry(points:Point[],keys:Field[],start:number,end:number,limit:number,bucket:number,w:number,h:number){
  const x=(t:number)=>(t-start)/(end-start)*w;
  const y=(v:number)=>h*(1-Math.max(0,Math.min(limit,v))/limit);
  return keys.map((key,index)=>{
    let path="",previous:number|null=null;
    const isolated:{t:number;v:number}[]=[];
    let lone:{t:number;v:number}|null=null,length=0;
    for(const p of points){
      const v=p[key];
      if(p.t<start||p.t>end||!valid(v)){if(length===1&&lone)isolated.push(lone);previous=null;length=0;continue;}
      const connected=previous!==null&&p.t-previous<=bucket*1.6;
      if(!connected){if(length===1&&lone)isolated.push(lone);length=0;lone={t:p.t,v};}
      path+=(connected?"L":"M")+x(p.t).toFixed(1)+","+y(v).toFixed(1);
      previous=p.t;length++;
    }
    if(length===1&&lone)isolated.push(lone);
    return <g key={key} stroke={colors[index]}><path d={path} fill="none" strokeDasharray={projectSeries(key)?"5 3":undefined} strokeWidth={1.8} vectorEffect="non-scaling-stroke"/>{isolated.map(p=><circle key={p.t} cx={x(p.t)} cy={y(p.v)} r={1.9} fill={colors[index]}/>)}</g>;
  });
}
function Trend({points,field,view,limit,mini=false,project=false}:{points:Point[];field:Field;view:Telemetry;limit:number;mini?:boolean;project?:boolean}){
  const [cursor,setCursor]=useState<number|null>(null), keys=useMemo<Field[]>(()=>field==="rx"?(project?["rx","tx","projectRx","projectTx"]:["rx","tx"]):[field],[field,project]);
  const label=(k:Field)=>project&&(k==="rx"||k==="tx")?(k==="rx"?"↓ 整机入站":"↑ 整机出站"):seriesNames[k];
  const end=view.now,start=end-ranges[view.range][1],w=mini?220:390,h=mini?28:105;
  const series=useMemo(()=>geometry(points,keys,start,end,limit,view.bucket,w,h),[points,keys,start,end,limit,view.bucket,w,h]);
  if(mini)return <svg className="host-spark" viewBox="0 0 220 28" preserveAspectRatio="none" aria-hidden="true">{series}</svg>;
  const item=cursor!=null&&points.length?points.reduce((a,b)=>Math.abs(a.t-cursor)<Math.abs(b.t-cursor)?a:b):undefined;
  const chosen=item&&cursor!=null&&Math.abs(item.t-cursor)<=view.bucket*1.6?item:undefined;
  const timeLabel=(t:number)=>new Date(t*1000).toLocaleString("zh-CN",{...(ranges[view.range][1]>=86400?{day:"2-digit" as const}:{}),hour:"2-digit",minute:"2-digit",hour12:false});
  const ticks=[0,.5,1];
  return <div className="host-trend"><svg className="plot-focus" viewBox="0 0 461 145" tabIndex={0} role="img" aria-label={(field==="rx"?"网络流量":seriesNames[field])+"历史折线图，可用左右键查看采样"}
    onPointerMove={e=>{const m=e.currentTarget.getScreenCTM();if(!m)return;const pos=new DOMPoint(e.clientX,e.clientY).matrixTransform(m.inverse());setCursor(pos.x>=62&&pos.x<=452?start+(pos.x-62)/w*(end-start):null);}}
    onPointerLeave={()=>setCursor(null)} onBlur={()=>setCursor(null)} onFocus={()=>setCursor(points.at(-1)?.t??null)}
    onKeyDown={e=>{if(e.key==="ArrowLeft"||e.key==="ArrowRight"){e.preventDefault();setCursor(Math.max(start,Math.min(end,(chosen?.t??cursor??end)+(e.key==="ArrowLeft"?-1:1)*view.bucket)));}}}>
    <g transform="translate(62 10)">{ticks.map(f=><g key={f}><line x1={0} x2={w} y1={h*f} y2={h*f}/><text x={-7} y={h*f+4} textAnchor="end">{field==="balance"?number(limit*(1-f),0):fmt(limit*(1-f),field)}</text></g>)}{series}
    {ticks.map(f=><text key={f} x={w*f} y={h+20} textAnchor={f===0?"start":f===1?"end":"middle"}>{timeLabel(start+(end-start)*f)}</text>)}
    {chosen&&<line className="crosshair" x1={(chosen.t-start)/(end-start)*w} x2={(chosen.t-start)/(end-start)*w} y1={0} y2={h}/>}</g></svg>
    <div className="trend-readout">{chosen?<>{clockTime(chosen.t)} · {keys.map(k=>label(k)+" "+fmt(chosen[k],k)).join(" / ")}{field==="balance"&&valid(chosen.cpu)?" · CPU "+fmt(chosen.cpu,"cpu"):""}</>:keys.map((k,i)=><span key={k} className={field==="rx"?"traffic-key":undefined} data-project={projectSeries(k)||undefined} style={{color:colors[i]}}>{label(k)}</span>)}{!points.some(p=>keys.some(k=>valid(p[k])))&&" · 等待采样"}</div></div>;
}
const jobNames:Record<string,string>={queued:"排队",launching:"启动中",running:"处理中",attention:"自动核对",passed:"诊断通过",failed:"需修正",resource_failed:"资源失败",cancelled:"已取消",stale:"版本不符"};
const activeStates=["running","launching","attention","queued"];
const heldStates=["claimed","review","validation_failed","conflict","retained","setup_failed"];
const sortJobs=(a:Job,b:Job)=>(b.sequence??0)-(a.sequence??0);
function progress(s?:Session,j?:Job):[number,string]{
  if(s?.state==="integrated"&&/^[A-Za-z0-9_-]{8,128}$/.test(s.commit||""))return [100,"已集成"];
  if(s?.state==="review"||s?.finish_job){const phase:Record<string,number>={"candidate":70,"build-admission":70,"full-build":80,"axiom-audit":90,"release-checks":97};return [phase[s.phase]??70,s.phase_label||"正式验收"];}
  if(s&&["validation_failed","setup_failed","retained","conflict"].includes(s.state))return [s.state==="validation_failed"?65:s.state==="setup_failed"?0:20,s.phase_label||s.state];
  const steps:Record<string,number>={queued:35,launching:40,attention:40,running:50,passed:65};
  return j?[steps[j.state]??20,jobNames[j.state]||j.state]:[20,s?.phase_label||"实现与证明"];
}
function WorkCard({s,j,mode,selected,latest}:{s?:Session;j?:Job;mode:"formal"|"source"|"node"|"history";selected:string|null;latest?:Job}){
  const id=j?.id??s?.finish_job,name=s?.task||j?.task,phase=progress(mode==="node"?undefined:s,j||latest);
  const label=mode==="formal"?(s?.phase_label||"正式验收"):j?jobNames[j.state]||j.state:s?.phase_label||"源码任务";
  const chosen=!!selected&&id===selected;
  return <article className={"compute-card monitor-job"+(chosen?" chosen":"")}><header><a className="task-key" href={"/?task="+encodeURIComponent(name||"")+(j?"&job="+encodeURIComponent(j.id):"")}>{name||"任务"}</a><span className="compute-state" data-state={j?.state||s?.finish_state}>{label}</span></header>
    {s?.title&&<p className="claim-subject" title={s.title}>{s.title}</p>}<small>持有者 · {s?.author||"未记录"}</small>
    {mode!=="history"&&<div className="stage-progress"><div><span>{phase[1]}</span><span>{phase[0]===100?"100%":"约 "+phase[0]+"%"}</span></div><progress max={100} value={phase[0]} aria-label="按流程阶段估算的进度"/></div>}
    {j&&<p className="compute-subject" title={j.path||j.kind}>{j.path||j.kind}</p>}
    <details className="request-detail" open={chosen||undefined}><summary>任务详情</summary><div>
      {(j?.next_action||s?.next_action)&&<p>{j?.next_action||s?.next_action}</p>}
      {id&&<p>请求 <code>{id}</code></p>}{j&&<p>尝试 {(j.attempt??0)+1}{j.slot!=null?" · 槽位 "+j.slot:""}{j.exit_code!=null?" · 退出码 "+j.exit_code:""}</p>}
      {j?.source_key&&<p>冻结源码 <code>{j.source_key}</code></p>}{mode==="formal"&&s?.queue_position!=null&&<p>队列位置 {s.queue_position}</p>}
      {s?.validation_updated_at&&<p>日志更新 {new Date(s.validation_updated_at).toLocaleString("zh-CN")} · {bytes(s.validation_bytes)}</p>}
      {s?.progress_line&&<pre>{s.progress_line}</pre>}{s?.validation_log&&<code>{s.validation_log}</code>}
    </div></details></article>;
}
function Workload({node,ops,selected}:{node:Host;ops:MonitorOps|null;selected:string|null}){
  if(!ops)return <section><h2>关联任务与诊断</h2><p className="measure-time">任务关联数据暂时无法获取。</p></section>;
  const {jobs,sessions}=ops;
  const sessionMap=new Map(sessions.map(s=>[s.id,s]));
  const local=jobs.filter(j=>j.node===node.id),active=local.filter(j=>activeStates.includes(j.state)).sort((a,b)=>activeStates.indexOf(a.state)-activeStates.indexOf(b.state)||sortJobs(a,b));
  const held=sessions.filter(s=>heldStates.includes(s.state)).sort((a,b)=>(b.updated||"").localeCompare(a.updated||""));
  const formal=node.id==="central"?held.filter(s=>s.state==="review"||s.finish_job).sort((a,b)=>Number(b.finish_state==="running")-Number(a.finish_state==="running")||(a.queue_position??Infinity)-(b.queue_position??Infinity)):[];
  const assigned=new Set(jobs.filter(j=>j.node&&activeStates.includes(j.state)).map(j=>j.session));
  const sources=held.filter(s=>!assigned.has(s.id)&&s.state!=="review"&&!s.finish_job);
  const represented=new Set(sources.map(s=>s.id));
  const pending=jobs.filter(j=>!j.node&&activeStates.includes(j.state)&&!represented.has(j.session));
  const recent=local.filter(j=>!activeStates.includes(j.state)).sort(sortJobs);
  const visible=recent.slice(0,12),linked=recent.find(j=>j.id===selected);
  if(linked&&!visible.includes(linked))visible.push(linked);
  return <><div className="host-policy"><strong>{ops.policy.label}</strong><span>{ops.policy.mode==="normal"?"优先反馈速度":"优先并发吞吐"}</span><a href="/?view=operations">查看调度与队列 ↗</a></div>
    <section><h2>关联任务与诊断</h2>{node.role==="formal_executor"&&<p className="measure-time">此节点执行正式构建与公理审计。<a href="/?view=operations">查看中央验收队列 ↗</a></p>}
    <div className="server-jobs">{active.map(j=><WorkCard key={j.id} j={j} s={sessionMap.get(j.session)} mode="node" selected={selected}/>)}{formal.map(s=><WorkCard key={s.id} s={s} mode="formal" selected={selected}/>)}</div>
    {!active.length&&!formal.length&&<p className="measure-time">当前没有分配给此节点的诊断请求。</p>}</section>
    {visible.length>0&&<details className="host-fold" open={linked?true:undefined}><summary>最近诊断 · {visible.length}</summary><div className="server-jobs">{visible.map(j=><WorkCard key={j.id} j={j} s={sessionMap.get(j.session)} mode="history" selected={selected}/>)}</div></details>}
    <details className="host-fold"><summary>源码任务 · 未分配执行节点（{sources.length+pending.length}）</summary><div className="server-jobs">{sources.map(s=>{
      const all=jobs.filter(j=>j.session===s.id).sort(sortJobs),waiting=all.find(j=>activeStates.includes(j.state)&&!j.node);
      return <WorkCard key={s.id} s={s} j={waiting} latest={all[0]} mode="source" selected={selected}/>;
    })}{pending.map(j=><WorkCard key={j.id} s={sessionMap.get(j.session)} j={j} mode="source" selected={selected}/>)}</div>{!sources.length&&!pending.length&&<p className="measure-time">没有未分配执行节点的源码任务。</p>}</details>
    <p className="measure-time">任务进度按实现、诊断、正式验收和集成阶段估算。</p></>;
}
function chooseRange():Range{
  const r=new URLSearchParams(location.search).get("range");return r&&Object.hasOwn(ranges,r)?r as Range:"1h";
}
function saveSelection(key:string,value:string){
  const url=new URL(location.href);url.searchParams.set("view","servers");url.searchParams.set(key,value);
  history.replaceState(history.state,"",url.pathname+url.search+url.hash);
}
function metricFoot(key:Field,n:Host,stale:boolean){
  if(stale)return "最后在线 "+clockTime(n.last_seen);
  const c=n.capacity||{};
  if(key==="cpu")return number(c.cpus,0)+" 个逻辑核心";
  if(key==="memory")return bytes(valid(c.memory_total)&&valid(c.memory_available)?c.memory_total-c.memory_available:null)+" / "+bytes(c.memory_total);
  if(key==="disk")return bytes(c.disk_used)+" / "+bytes(c.disk_total);
  return "↑ 出站 "+fmt(n.current?.tx,"tx");
}
function Traffic({node,range}:{node:Host;range:Range}){
  const n=node.network_totals;
  return <><dl className="host-defs">{[["合计",n?.total_bytes],["↓ 入站",n?.rx_bytes],["↑ 出站",n?.tx_bytes]].map(([k,v])=><div key={String(k)}><dt>{k}</dt><dd>{bytes(v)}</dd></div>)}</dl><small className="measure-time">{ranges[range][0]}累计 · {!n||!valid(n.total_bytes)?"等待流量采样":n.partial?"采样覆盖 "+duration(Math.min(n.period_seconds,n.covered_seconds))+"，仅累计有记录的时段":n.estimated?"按采样估算":"按采样累计"}</small></>;
}
export function mergeNetworkHistory(host:Point[], project:ProjectTraffic["history"], end:number):Point[]{
  const points=new Map(host.map(p=>[p.t,p]));
  for(const [t,projectRx,projectTx] of project){
    if(t<=end)points.set(t,{...points.get(t),t,projectRx,projectTx});
  }
  return Array.from(points.values()).sort((a,b)=>a.t-b.t);
}

function useProjectTraffic(central:boolean,range:Range,observed?:number){
  const [data,setData]=useState<ProjectTraffic|null>(null);
  useEffect(()=>{
    if(!central||observed===undefined)return;
    const controller=new AbortController();
    async function load(){
      try{
        const response=await fetch("/project-network-"+range+".json",{
          cache:"no-store",signal:AbortSignal.any([controller.signal,AbortSignal.timeout(8000)])});
        if(!response.ok)throw Error("HTTP "+response.status);
        const result:ProjectTraffic=await response.json();
        if(result.seconds!==ranges[range][1]||!valid(result.now)||!Array.isArray(result.history))
          throw Error("Invalid traffic history");
        if(!controller.signal.aborted)setData(result);
      }catch{if(!controller.signal.aborted)setData(null);}
    }
    void load();
    return ()=>controller.abort();
  },[central,range,observed]);
  return central&&data?.seconds===ranges[range][1]?data:null;
}

function ProjectTotals({data}:{data:ProjectTraffic|null}){
  const coverage=data&&data.history.length
    ? "链路计数覆盖 "+duration(data.packet_seconds)+"，专用隧道覆盖 "+duration(data.tunnel_seconds)+" · "+clockTime(data.now)+" 更新"
    : "等待项目流量采样";
  return <div className="project-traffic"><dl className="host-defs">
    <div><dt>↓ 项目入站累计</dt><dd>{bytes(data?.rx_bytes)}</dd></div>
    <div><dt>↑ 项目出站累计</dt><dd>{bytes(data?.tx_bytes)}</dd></div>
  </dl><small className="measure-time">{coverage}</small>
  <details><summary>项目流量统计范围</summary><p>按看板 8443 端口、ecs8 和 ecs222 节点的 IP 字节，以及 WSL、pc-ubuntu、Arch 隧道中采样到的项目服务连接估算。其他共享 SSH 会话无法归属，短连接可能漏采。各链路从有采样时开始累计。</p></details></div>;
}
export function ServerMonitor(){
  const [range,setRange]=useState<Range>(chooseRange),[selected,setSelected]=useState(()=>new URLSearchParams(location.search).get("server")||"central");
  const [view,setView]=useState<Telemetry|null>(null),[failed,setFailed]=useState(false),[busy,setBusy]=useState(false);
  const [serverOffset]=useState(0);
  const refresh=useRef<()=>void>(()=>{});
  useEffect(()=>{
    const controller=new AbortController();let inflight=false;
    async function load(){
      if(inflight||document.hidden)return;
      inflight=true;setBusy(true);
      try{
        const next=await apiFetch<Telemetry>("/api/monitor?range="+range,{cache:"no-store",signal:AbortSignal.any([controller.signal,AbortSignal.timeout(25000)])});
        if(next.range!==range||!Array.isArray(next.nodes))throw Error("监控记录不完整");
        if(!controller.signal.aborted){setView(next);setFailed(false);}
      }catch{if(!controller.signal.aborted)setFailed(true);}
      finally{inflight=false;if(!controller.signal.aborted)setBusy(false);}
    }
    refresh.current=load;void load();
    const timer=setInterval(load,15000);
    document.addEventListener("visibilitychange",load);
    return ()=>{controller.abort();clearInterval(timer);document.removeEventListener("visibilitychange",load);};
  },[range]);
  const now=Date.now()/1000+serverOffset;
  const stale=(n:Host)=>failed||!n.online||!valid(n.sampled_at)||now-n.sampled_at>45;
  const shown=view?.range===range?view:null,node=shown?.nodes.find(n=>n.id===selected)||shown?.nodes[0];
  const networkPoints=node?.history||[];
  const totals=networkPoints.reduce((m,p)=>Math.max(m,p.rx??0,p.tx??0),1024)*1.12;
  const selectedJob=new URLSearchParams(location.search).get("job");
  return <section className="page-sheet server-page"><header className="page-heading"><div><h1>服务器监控</h1><p className="measure-time">{shown?clockTime(shown.now)+" 更新 · 每 15 秒刷新":"正在读取监控记录…"}</p></div><div className="server-controls"><div className="segment" role="group" aria-label="历史时间范围">{(Object.keys(ranges) as Range[]).map(key=><button key={key} aria-pressed={key===range} onClick={()=>{saveSelection("range",key);setRange(key);}}>{ranges[key][0]}</button>)}</div><button className="monitor-action" disabled={busy} onClick={()=>refresh.current()}>{busy?"刷新中":"刷新"}</button></div></header>
  {failed&&<p className="notice" role="status">监控数据暂时无法更新，15 秒后重试。上次取得的历史曲线仍可查看。</p>}
  {shown&&<><h2>服务器 <small>{shown.nodes.filter(n=>!stale(n)).length} 台在线 / {shown.nodes.filter(n=>n.enabled).length} 台已启用</small></h2>
  <div className="host-list">{shown.nodes.map(n=>{const aged=stale(n),v=n.current||{},net=!aged&&valid(v.rx)&&valid(v.tx)?v.rx+v.tx:null;
    const jobs=shown.operations?.jobs.filter(j=>j.node===n.id&&["running","launching","attention"].includes(j.state)).length;
    return <button key={n.id} aria-pressed={n.id===node?.id} className="host-choice" onClick={()=>{setSelected(n.id);saveSelection("server",n.id);}}>
    <span className="host-title"><strong>{n.label}</strong><span className="compute-state" data-state={!n.enabled?"disabled":aged?"offline":"online"}>{!n.enabled?"已停用":aged?"无新采样":n.role==="formal_executor"?"在线 · 正式验收":"在线"}</span></span>
    <small>{n.ip}</small><span className="host-mini">{fields.map(([k,title])=><span key={k}><small>{title.replace("使用率","")}</small><strong>{k==="rx"?fmt(net,"rx"):fmt(aged?null:v[k],k)}</strong></span>)}</span><small>{n.role==="formal_executor"?"正式构建与公理审计":jobs==null?"诊断状态暂不可用":"诊断 "+jobs+" 个"+(n.id==="central"&&shown.operations?.finish_queue?" · 正式验收流程 "+shown.operations.finish_queue+" 个":"")}</small></button>;})}</div>
  {node&&<><h2>{node.label}</h2><p className="measure-time host-address">{[node.ip,node.hostname,...(node.addresses||[])].filter((x,i,a)=>x&&a.indexOf(x)===i).join(" · ")}</p>
  <div className="host-metrics">{fields.map(([k,title])=><article className="telemetry-block host-kpi" key={k}><small>{title}{k==="rx"?" · 入站":""}</small><strong>{fmt(stale(node)?null:node.current?.[k],k)}</strong><small>{metricFoot(k,node,stale(node))}</small><Trend mini field={k} points={k==="rx"?networkPoints:node.history||[]} view={shown} limit={k==="rx"?totals:100}/></article>)}</div>
  <h2>资源趋势</h2><div className="host-charts">{fields.map(([k,title])=><article key={k} className="telemetry-block host-chart"><header><h3>{title}</h3><small>{shown.bucket} 秒均值</small></header><Trend field={k} points={k==="rx"?networkPoints:node.history||[]} view={shown} limit={k==="rx"?totals:100}/>{k==="rx"&&<Traffic node={node} range={range}/>}</article>)}</div>
  <Workload node={node} ops={shown.operations} selected={selectedJob}/></>}{!shown.nodes.length&&<p className="measure-time">尚无服务器记录。</p>}</>}</section>;
}

