import { useEffect, useMemo, useState } from "react";
import { adminCardRollbackAction, cancelJob, forceCloseSession } from "./api";
import { promptDialog } from "./DialogHost";
import type { DeclarationLink } from "./math";
import type { LeanModule } from "./schema";

export function useDeclarationLinks(modules: readonly LeanModule[] | null | undefined): DeclarationLink[] {
  return useMemo(
    () =>
      (modules || []).flatMap(m =>
        m.declarationIndex.map(d => ({ name: d.name, path: m.path, line: d.line })),
      ),
    [modules],
  );
}

export function useNowSec(active: boolean): number {
  const [nowSec, setNowSec] = useState(() => Math.floor(Date.now() / 1000));
  useEffect(() => {
    if (!active) return;
    setNowSec(Math.floor(Date.now() / 1000));
    const timer = window.setInterval(() => setNowSec(Math.floor(Date.now() / 1000)), 1000);
    return () => window.clearInterval(timer);
  }, [active]);
  return nowSec;
}

export function useMediaQuery(query: string): boolean {
  const [matches, setMatches] = useState(() => window.matchMedia(query).matches);
  useEffect(() => {
    const mq = window.matchMedia(query);
    const sync = () => setMatches(mq.matches);
    sync();
    mq.addEventListener("change", sync);
    return () => mq.removeEventListener("change", sync);
  }, [query]);
  return matches;
}

export function useCoarsePointer(): boolean {
  return useMediaQuery("(pointer: coarse)");
}

export async function promptCancelJob(
  jobId: string,
  jobLabel: string,
  defaultReason = "在运行台手动取消",
): Promise<boolean> {
  const reason = await promptDialog({
    title: "取消进行中作业",
    message: `确定取消进行中的作业 ${jobLabel} 吗？\n请输入取消原因：`,
    defaultValue: defaultReason,
    confirmLabel: "确认取消作业",
    danger: true,
  });
  if (reason === null) return false;
  await cancelJob(jobId, reason.trim() || defaultReason);
  return true;
}

export async function promptForceCloseSession(
  sessionId: string,
  sessionLabel: string,
  defaultReason = "管理员强制释放",
): Promise<boolean> {
  const reason = await promptDialog({
    title: "强制释放会话",
    message: `确定强制释放会话 ${sessionLabel} 吗？请输入原因：`,
    defaultValue: defaultReason,
    confirmLabel: "确认释放",
    danger: true,
  });
  if (reason === null) return false;
  await forceCloseSession(sessionId, reason.trim() || defaultReason);
  return true;
}

export async function promptCardRollback(
  projectId: string,
  cardCode: string,
  action: "reopen" | "rollback_split" | "rollback_to_genesis",
): Promise<boolean> {
  const isGenesis = action === "rollback_to_genesis";
  const reason = await promptDialog({
    title: isGenesis ? "回滚 TERMINAL 至 GENESIS" : `执行 ${action}`,
    message: isGenesis
      ? `确定将终极卡 ${cardCode} 撤销并回滚至 GENESIS 吗？\n此操作将回滚其未完成的子拆卡（保留已完成主线子卡）、删除主线中的 TERMINAL 目标文件，并重新开放 GENESIS 供重新建构。\n请输入回滚原因：`
      : `确定对 ${cardCode} 执行 ${action} 吗？请输入原因：`,
    defaultValue: isGenesis ? "管理员手动回滚 TERMINAL 至 GENESIS" : `管理员执行 ${action}`,
    confirmLabel: isGenesis ? "确认退回 GENESIS" : "确认执行",
    danger: true,
  });
  if (reason === null) return false;
  await adminCardRollbackAction(projectId, cardCode, action, reason);
  return true;
}
