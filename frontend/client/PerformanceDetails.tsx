import { useEffect, useState } from "react";
import "./performance-details.css";
import { apiFetch } from "./api";
import { VlSelect } from "./FormControls";

type Field = "total" | "wait" | "run" | "prepare" | "build" | "audit" | "finish";
type Phase = Exclude<Field, "total" | "wait" | "run">;
type Lane = "formal" | "ordinary";
type Measure = {n:number; mean:number|null; p90:number|null};
type Job = {
  id:string; task:string|null; state:string; node:string|null; owner:string|null; path:string|null; end:number;
  retried:boolean; values:Partial<Record<Field,number>>; trace?:string; extra?:Record<string,number>;
};
type Batch = {
  seen:number; expected:number|null; rank:Partial<Record<Field,string[]>>; jobs:Record<string,Job>;
};
type Formal = Batch & {complete:number; stages:Record<Phase,Measure>; previous?:Record<Phase,Measure>};
type NodeStats = {name:string; total:number; failed:number; retried:number; wait:Measure; run:Measure};
type Diagnostic = Batch & {nodes:NodeStats[]};
type Period = {formal:Formal; ordinary:Diagnostic};
type Report = {version:1; at:number; windows:Record<string,Period>};
type Format = (n:number|null|undefined)=>string;
const phases:Phase[]=["prepare","build","audit","finish"];
const names:Record<Field,string>={
  total:"端到端",wait:"排队等待",run:"处理总耗时",prepare:"编译前准备",build:"验收节点构建",
  audit:"验收公理审计",finish:"发布与收尾",
};
const spans:Record<Phase,string>={
  prepare:"工作区物化与种子恢复",build:"Lake 完整编译阶段",
  audit:"AxiomAudit 显式公理审计",finish:"合并检查与 Revision 发布",
};
const extraNames:Record<string,string>={
  candidate:"候选准备",copy:"候选复制",seal:"冻结输入校验",publish:"发布事务",finalHash:"工作区终态校验",
  buildCall:"中央等待构建调用",auditCall:"中央等待审计调用",
};
const outcomes:Record<string,string>={integrated:"已集成",passed:"诊断通过",failed:"失败",resource_failed:"资源失败",cancelled:"已取消",stale:"版本已变"};
const missing:Record<string,string>={unrecorded:"缺少可归属的节点阶段回执",large:"历史日志超出轻量采集上限",multiple:"有多次构建或候选，阶段无法唯一归属",clock:"回执时序与请求边界不符",partial:"回执不完整，仅展示已记录阶段"};
const stamp=(v:number)=>new Date(v*1000).toLocaleString("zh-CN",{month:"2-digit",day:"2-digit",hour:"2-digit",minute:"2-digit",hour12:false});

function usePerformanceReport(){
  const [report,setReport]=useState<Report>(),[failed,setFailed]=useState(false);
  useEffect(()=>{
    const controller=new AbortController();
    let loading=false;
    async function load(){
      if(loading||document.hidden)return;
      loading=true;
      try{
        const data=await apiFetch<Report>("/api/queue-performance",{
          cache:"no-store",signal:AbortSignal.any([controller.signal,AbortSignal.timeout(20000)]),
        });
        if(data.version!==1||!data.windows?.["24"]?.formal?.stages||!Number.isFinite(data.at))throw Error();
        const now=Date.now()/1000;
        if(!controller.signal.aborted){setReport(data);setFailed(now-data.at>600);}
      }catch{if(!controller.signal.aborted)setFailed(true);}
      finally{loading=false;}
    }
    void load();
    const timer=setInterval(load,60000);
    document.addEventListener("visibilitychange",load);
    return ()=>{controller.abort();clearInterval(timer);document.removeEventListener("visibilitychange",load);};
  },[]);
  return {report,failed};
}

function PhaseTable({data,format,choose}:{data:Formal;format:Format;choose:(phase:Phase)=>void}){
  const total=phases.reduce((n,p)=>n+(data.stages[p]?.mean??0),0);
  const longest=phases.reduce((a,b)=>(data.stages[b]?.mean??0)>(data.stages[a]?.mean??0)?b:a);
  return <section className="perf-section" aria-label="中央验收阶段">
    <div className="perf-heading"><h2>中央验收阶段</h2><small>{data.complete} / {data.expected??data.seen} 个结束请求有真实分阶段计时</small></div>
    {data.complete>0?<><p className="perf-finding"><strong>{names[longest]}</strong>平均 {format(data.stages[longest]?.mean)}{total>0?"，占处理时间的 "+Math.round(100*(data.stages[longest]?.mean??0)/total)+"%。":"。"}</p>
    <p className="perf-note">编译前平均 {format(data.stages.prepare?.mean)}，节点构建平均 {format(data.stages.build?.mean)}，公理审计平均 {format(data.stages.audit?.mean)}，发布收尾平均 {format(data.stages.finish?.mean)}。</p>
    {total>0&&<div className="phase-strip" aria-hidden="true">{phases.map(p=><i key={p} data-phase={p} style={{flexGrow:data.stages[p]?.mean??0}}/>)}</div>}
    <div className="table-scroll"><table className="queue-table phase-table"><thead><tr><th>阶段</th><th>平均</th><th>P90</th>{data.previous&&<th>平均较前一窗口</th>}</tr></thead>
    <tbody>{phases.map(p=>{
      const m=data.stages[p]||{n:0,mean:null,p90:null},old=data.previous?.[p];
      const delta=old&&old.n>=3&&m.n>=3&&old.mean!=null&&m.mean!=null?m.mean-old.mean:null;
      return <tr key={p}><th><button className="phase-link" onClick={()=>choose(p)} title={"查看按"+names[p]+"排序的慢请求"}><i data-phase={p}/>{names[p]} ↗</button><small>{spans[p]}</small></th>
        <td>{format(m.mean)}</td><td>{format(m.p90)}</td>{data.previous&&<td title={old?"本窗口 "+m.n+" 个，上窗口 "+old.n+" 个完整样本":undefined}>{delta==null?"—":Math.abs(delta)<0.5?"持平":(delta>0?"+":"−")+format(Math.abs(delta))}</td>}</tr>;
    })}</tbody></table></div></>:<p className="measure-time">本窗口暂无带分阶段实测计时的验收回执（早先未采集分阶段的记录不作估算）。可在慢请求中查看总耗时。</p>}
    <p className="perf-note">仅统计实际落库记录了真实编译/审计阶段耗时的请求，绝不做比例估算。</p>
  </section>;
}

function JobDetails({job,formal,format}:{job:Job;formal:boolean;format:Format}){
  const fields:Field[]=formal?["total","wait","run",...phases]:["total","wait","run"];
  return <div className="perf-job-detail">
    <p><strong>{job.task||"任务未记录"}</strong> · {job.owner||"持有者未记录"} · {outcomes[job.state]||job.state} · {stamp(job.end)} 结束</p>
    <dl>{fields.map(k=><div key={k}><dt>{names[k]}</dt><dd>{format(job.values[k])}</dd></div>)}</dl>
    {formal&&job.trace==="complete"&&<p>公理审计 {format(job.values.audit)}，合并校验与发布收尾 {format(job.values.finish)}。</p>}
    {formal&&job.trace!=="complete"&&<p>{missing[job.trace||""]||"阶段数据不完整"}。</p>}
    {job.retried&&<p>诊断发生过重试，仅展示端到端时间。</p>}
    {job.extra&&Object.keys(job.extra).length>0&&<><h4>日志中的单项计时</h4><dl>{Object.entries(extraNames).filter(([k])=>job.extra?.[k]!=null).map(([k,label])=><div key={k}><dt>{label}</dt><dd>{format(job.extra![k])}</dd></div>)}</dl><small>这些计时可能包含或交叠，例如候选准备包含复制。中央调用耗时包括传输、等待和回执。</small></>}
    {job.path&&<p>{job.path}</p>}<p>请求 <code>{job.id}</code>{job.task&&<> · <a href={"/?task="+encodeURIComponent(job.task)}>查看任务 ↗</a></>}</p>
  </div>;
}
function NodeTable({nodes,format}:{nodes:NodeStats[];format:Format}){
  return <section className="perf-section"><div className="perf-heading"><h2>普通诊断节点</h2><small>按请求记录的执行节点分组</small></div>{nodes.length?<div className="table-scroll"><table className="queue-table"><thead><tr><th>执行节点</th><th>结束</th><th>等待 P90</th><th>处理 P90</th><th>失败</th><th>发生重试</th></tr></thead><tbody>
    {nodes.map(n=><tr key={n.name}><th>{n.name}</th><td>{n.total}</td><td title={n.wait.n+" 个有效样本"}>{format(n.wait.p90)}</td><td title={n.run.n+" 个有效样本"}>{format(n.run.p90)}</td><td>{n.failed}</td><td>{n.retried}</td></tr>)}
  </tbody></table></div>:<p className="measure-time">这个窗口还没有结束的普通诊断。</p>}<p className="perf-note">节点按最终记录归属。等待包含分派前的排队；失败计入诊断失败和资源失败。</p></section>;
}

export function PerformanceDetails({hours,format}:{hours:string;format:Format}){
  const {report,failed}=usePerformanceReport();
  const [lane,setLane]=useState<Lane>("formal"),[field,setField]=useState<Field>("total"),[opened,setOpened]=useState<string|null>(null);
  const rankingAnchor="slow-requests";
  const period=report?.windows[hours];
  if(!period)return <p className={failed?"notice":"measure-time"} role="status">{failed?"暂时无法获取阶段观测，稍后自动重试。":"正在读取验收阶段和慢请求…"}</p>;
  const batch=period[lane],fields:Field[]=lane==="formal"?["total","wait","run",...phases]:["total","wait","run"];
  const ranked=(batch.rank[field]||[]).map(id=>batch.jobs[id]);
  const incomplete=batch.expected!=null&&batch.seen<batch.expected;
  function choose(p:Phase){
    setLane("formal");setField(p);setOpened(null);
    document.getElementById(rankingAnchor)?.scrollIntoView({block:"start"});
  }
  return <div className="perf-details">
    {failed&&<p className="notice" role="status">阶段观测暂时无法更新，显示 {stamp(report!.at)} 的记录。</p>}
    <PhaseTable data={period.formal} format={format} choose={choose}/>
    <section className="perf-section" id={rankingAnchor}><div className="perf-heading"><h2>慢请求</h2>
      <div className="perf-controls"><div className="segment" role="group" aria-label="慢请求队列">{(["formal","ordinary"] as const).map(k=><button key={k} aria-pressed={lane===k} onClick={()=>{setLane(k);setField("total");setOpened(null);}}>{k==="formal"?"中央验收":"普通诊断"}</button>)}</div>
      <div style={{ display: "inline-flex", alignItems: "center", gap: 8 }}>
        <span>按</span>
        <VlSelect
          size="sm"
          ariaLabel="选择慢请求排序指标"
          value={field}
          options={fields.map(k => ({ value: k, label: names[k] }))}
          onChange={v => { setField(v as Field); setOpened(null); }}
        />
        <span>排序</span>
      </div></div></div>
      <p className="perf-note">窗口内结束的 {batch.expected??batch.seen} 个请求{incomplete?"，已载入 "+batch.seen+" 个，当前榜单与节点统计覆盖这部分记录":""}。按有效耗时从长到短显示前 12 个。阶段观测于 {stamp(report!.at)}。</p>
      {ranked.length?<div className="table-scroll"><table className="queue-table perf-ranking"><thead><tr><th>任务 / 详情</th><th>{names[field]}</th><th>排队 / 处理</th><th>{lane==="formal"?"结果":"执行节点"}</th><th>结束时间</th></tr></thead>
      <tbody>{ranked.map(job=><RankedJob key={job.id} job={job} field={field} formal={lane==="formal"} format={format} open={opened===job.id} toggle={()=>setOpened(opened===job.id?null:job.id)}/>)}</tbody></table></div>:<p className="measure-time">所选队列和阶段暂无可计时的结束请求。</p>}
    </section>
    <NodeTable nodes={period.ordinary.nodes} format={format}/>
    {period.ordinary.expected!=null&&period.ordinary.seen<period.ordinary.expected&&<p className="perf-note">节点统计当前覆盖 {period.ordinary.seen} / {period.ordinary.expected} 个普通请求。完整历史正在更新。</p>}
    <details className="method"><summary>阶段计时口径</summary><p>端到端从入队算到终态。处理从开始处理算到终态。Arch 构建与审计取同一候选执行回执的起止时间。编译前准备包括冻结输入核对、准备候选及交付构建；审计后收尾包括回传、核对和发布等环节，详细日志能单独记录其中部分步骤。</p><p>跨主机边界依赖服务器时钟。发现倒序、重复候选或缺少回执时，不拼接完整时间线。历史请求仍可按已知耗时排序。「—」表示缺少有效测量。</p></details>
  </div>;
}

function RankedJob({job,field,formal,format,open,toggle}:{job:Job;field:Field;formal:boolean;format:Format;open:boolean;toggle:()=>void}){
  return <><tr><th><button className="perf-task" aria-expanded={open} onClick={toggle}>{open?"▾":"▸"} {job.task||"任务未记录"}</button></th><td className="rank-time">{format(job.values[field])}</td>
    <td>{format(job.values.wait)} / {format(job.values.run)}</td><td>{formal?(outcomes[job.state]||job.state):(job.node||"未记录")}</td><td>{stamp(job.end)}</td></tr>
    {open&&<tr><td colSpan={5}><JobDetails job={job} formal={formal} format={format}/></td></tr>}</>;
}

