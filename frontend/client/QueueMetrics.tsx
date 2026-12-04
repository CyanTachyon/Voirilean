import { PerformanceDetails } from "./PerformanceDetails";
import { useCallback, useEffect, useState } from "react";
import { apiFetch } from "./api";
export type QueueRow = {id:string;task:string|null;session:string;owner:string|null;state:string;phase:string|null;sequence:number|null;enter:number|null;submitted:number|null;start:number|null;end:number|null;node:string|null;slot:number|null;path:string|null;commit:string|null;exit:number|null;source:string|null};
type Measure = {n:number;mean:number|null;p90:number|null};
type WindowStats = {total:number;success:number;wait:Measure;run:Measure};
type Queue = {active:QueueRow[];recent:QueueRow[];windows:Record<string,WindowStats>};
export type QueueView = {at:number;historyAt?:number|null;formal:Queue;ordinary:Queue};
export function useQueueView() {
  const [value,setValue]=useState<QueueView>(), [error,setError]=useState("");
  const [reloadTick, setReloadTick] = useState(0);
  const refresh = useCallback(() => setReloadTick(t => t + 1), []);
  useEffect(()=>{
    let live=true, inflight=false;
    const controller=new AbortController();
    async function load() {
      if(inflight)return;
      inflight=true;
      try {
        const next = await apiFetch<QueueView>("/api/queue-observations?period=" + Math.floor(Date.now() / 15000), {
          cache: "no-store",
          signal: AbortSignal.any([controller.signal, AbortSignal.timeout(15000)]),
        });
        if (!next.formal?.windows || !next.ordinary?.windows || !Number.isFinite(next.at)) throw Error();
        if (live) { setValue(next); setError(Date.now() / 1000 - next.at > 120 ? "队列观测更新延迟，显示最近记录。" : ""); }
      } catch { if (live) setError("暂时无法更新队列观测，正在重试。"); }
      finally{inflight=false;}
    }
    void load();const timer=setInterval(load,15000);
    return ()=>{live=false;controller.abort();clearInterval(timer);};
  },[reloadTick]);
  return {value,error,refresh};
}
export function duration(seconds:number|null|undefined) {
  if(seconds==null || !Number.isFinite(seconds) || seconds<0)return "—";
  const n=Math.round(seconds);
  if(n<60)return n+" 秒";
  if(n<3600)return Math.floor(n/60)+" 分 "+n%60+" 秒";
  return Math.floor(n/3600)+" 小时 "+Math.floor(n%3600/60)+" 分";
}
export const clockTime=(epoch:number|null|undefined)=>epoch==null?"—":new Date(epoch*1000).toLocaleString("zh-CN",{month:"2-digit",day:"2-digit",hour:"2-digit",minute:"2-digit",second:"2-digit",hour12:false});

function LiveQueues({value}:{value?:QueueView}){
  const labels:Record<string,string>={
    "full-validation":"完整验收", "waiting-canonical":"等待中央准备候选", "waiting-central":"等待验收",
    "admitting":"准备节点", "transferring":"传输输入", "remote-starting":"启动节点",
    "remote-executing":"节点执行", "transferred":"输入已传输",
  };
  return <section aria-label="当前积压"><h2>当前积压</h2><div className="perf-live">
    {([["formal","中央验收"],["ordinary","普通诊断"]] as const).map(([key,title])=>{
      const rows=value?.[key].active;
      if(!rows||!value)return <article key={key}><h3>{title}</h3><p>正在读取队列…</p></article>;
      const waiting=rows.filter(r=>r.state==="queued");
      const active=rows.filter(r=>r.state==="running"||r.state==="launching");
      const attention=rows.filter(r=>r.state==="attention");
      const pending=waiting.filter(r=>(r.enter??r.submitted)!=null).sort((a,b)=>(a.enter??a.submitted)!-(b.enter??b.submitted)!)[0];
      const longest=active.filter(r=>r.start!=null).sort((a,b)=>a.start!-b.start!)[0];
      return <article key={key}><h3>{title}</h3><p>{active.length} 个处理中 · {waiting.length} 个排队{attention.length>0&&" · "+attention.length+" 个待核对"}</p>
        {pending&&<small>等待最久 · {pending.task||"任务未记录"} · {duration(value.at-(pending.enter??pending.submitted)!)}</small>}
        {longest&&<small>处理最久 · {longest.task||"任务未记录"} · {duration(value.at-longest.start!)}{longest.phase&&" · "+(labels[longest.phase]||longest.phase)}</small>}
        {rows.length>0&&<p><a href="/?view=operations">查看当前请求 ↗</a></p>}</article>;
    })}</div></section>;
}

export function QueueMetrics(){
  const {value,error}=useQueueView(), [hours,setHours]=useState("24");
  const periods=[["1","1 小时"],["24","24 小时"],["168","7 天"]];
  const rows=[["ordinary","普通队列"],["formal","中央验收"]] as const;
  return <section className="page-sheet performance"><header className="page-heading"><h1>性能监控</h1><div className="segment" role="group" aria-label="统计时间范围">{periods.map(([id,label])=><button key={id} aria-pressed={hours===id} onClick={()=>setHours(id)}>{label}</button>)}</div></header>
    <p className="measure-time">{value?(value.historyAt===null?"正在准备历史统计…":"耗时统计更新于 "+clockTime(value.historyAt??value.at))+" · 活动队列更新于 "+clockTime(value.at):"正在读取队列观测…"}</p>{error&&<p role="status" className="notice">{error}</p>}
    <h2>队列耗时</h2><div className="performance-grid">{rows.map(([key,title])=>{
      const stats=value?.[key].windows[hours];
      return <section key={key} className="performance-block"><h3>{title}</h3><dl>{([["wait","等待时间"],["run","处理时间"]] as const).map(([field,name])=><div key={field}><dt>{name}</dt><dd><strong>{duration(stats?.[field].mean)}</strong><span>平均</span></dd><dd><b>{duration(stats?.[field].p90)}</b><span>P90</span></dd><dd className="sample-count">{stats?stats[field].n:"—"} 个有效样本</dd></div>)}</dl><p>{stats?`结束 ${stats.total} 个请求，其中${key==="formal"?"集成":"通过"} ${stats.success} 个`:"正在读取…"}</p></section>;
    })}</div>
    <LiveQueues value={value}/>
    <PerformanceDetails hours={hours} format={duration}/>
    <details className="method" open><summary>统计口径</summary><p>按请求结束时间选择窗口。等待从登记入队算到实际开始，处理从实际开始算到结束。中央验收的处理时间包含候选准备、构建、审计和发布。P90 表示 90% 的有效样本在这个时长内完成相应阶段。</p><p>成功和失败均可计时。缺少对应时间、时间顺序异常或发生普通队列自动重试的记录不计入相应耗时。无有效样本时显示「—」。</p></details></section>;
}


