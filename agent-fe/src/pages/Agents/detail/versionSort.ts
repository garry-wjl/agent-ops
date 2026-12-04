import type { AgentVersionVO } from '@/types';

function timeOf(value?: string): number {
  if (!value) return 0;
  const t = new Date(value).getTime();
  return Number.isNaN(t) ? 0 : t;
}

/**
 * 版本列表默认排序：草稿置顶 → 在线版本 → 创建时间倒序 → 发布时间倒序。
 * 创建时间必备：DRAFT 的 publishedAt 为空，仅按发布时间排会把最新草稿排到末尾。
 */
export function compareAgentVersions(a: AgentVersionVO, b: AgentVersionVO): number {
  const aDraft = a.status === 'DRAFT';
  const bDraft = b.status === 'DRAFT';
  if (aDraft !== bDraft) return aDraft ? -1 : 1;

  const aCurrent = !!a.current;
  const bCurrent = !!b.current;
  if (aCurrent !== bCurrent) return aCurrent ? -1 : 1;

  const byCreateTime = timeOf(b.createTime) - timeOf(a.createTime);
  if (byCreateTime !== 0) return byCreateTime;

  const byPublishedAt = timeOf(b.publishedAt) - timeOf(a.publishedAt);
  if (byPublishedAt !== 0) return byPublishedAt;
  return 0;
}

export function sortAgentVersions(list: AgentVersionVO[]): AgentVersionVO[] {
  return [...list].sort(compareAgentVersions);
}
