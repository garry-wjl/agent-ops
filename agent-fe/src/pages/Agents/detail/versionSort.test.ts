import { describe, expect, it } from 'vitest';
import { sortAgentVersions } from './versionSort';
import type { AgentVersionVO } from '@/types';

function v(partial: Partial<AgentVersionVO>): AgentVersionVO {
  return { num: partial.num ?? 'AVN', agentNum: 'AG', status: 'PUBLISHED', ...partial };
}

describe('sortAgentVersions', () => {
  it('草稿置顶，其余按创建时间倒序', () => {
    const rows = sortAgentVersions([
      v({ num: 'old', createTime: '2026-11-01 10:00:00' }),
      v({ num: 'draft', status: 'DRAFT', createTime: '2026-11-02 10:00:00' }),
      v({ num: 'new', createTime: '2026-12-01 10:00:00' }),
    ]);
    expect(rows.map((r) => r.num)).toEqual(['draft', 'new', 'old']);
  });

  it('DRAFT 的 publishedAt 为空也不影响排序（回归）', () => {
    const rows = sortAgentVersions([
      v({ num: 'published', publishedAt: '2026-12-01 10:00:00', createTime: '2026-12-01 10:00:00' }),
      v({ num: 'draft', status: 'DRAFT', createTime: '2026-12-02 10:00:00' }),
    ]);
    expect(rows[0].num).toBe('draft');
  });

  it('创建时间相同则按发布时间倒序，缺失时间视为最早', () => {
    const rows = sortAgentVersions([
      v({ num: 'noTime' }),
      v({ num: 'later', createTime: '2026-12-01 10:00:00', publishedAt: '2026-12-03 10:00:00' }),
      v({ num: 'earlier', createTime: '2026-12-01 10:00:00', publishedAt: '2026-12-02 10:00:00' }),
    ]);
    expect(rows.map((r) => r.num)).toEqual(['later', 'earlier', 'noTime']);
  });
});
