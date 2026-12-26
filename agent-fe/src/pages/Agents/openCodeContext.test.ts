import { describe, expect, it } from 'vitest';
import {
  defaultOpenCodeCompactionTrigger,
  effectiveOpenCodeInputWindow,
  isOpenCodeProfile,
  openCodeContextPayload,
  validateOpenCodeContext,
} from './openCodeContext';

describe('openCodeContext', () => {
  it('calculates effective input window with OpenCode defaults', () => {
    expect(effectiveOpenCodeInputWindow()).toBe(200_000);
    expect(effectiveOpenCodeInputWindow({ inputTokens: 100_000 })).toBe(100_000);
    expect(effectiveOpenCodeInputWindow({ contextTokens: 256_000 })).toBe(256_000);
    expect(
      effectiveOpenCodeInputWindow({ contextTokens: 200_000, inputTokens: 128_000 }),
    ).toBe(128_000);
    expect(
      effectiveOpenCodeInputWindow({ contextTokens: 128_000, inputTokens: 256_000 }),
    ).toBe(128_000);
  });

  it('calculates OpenCode default auto-compaction trigger', () => {
    expect(defaultOpenCodeCompactionTrigger(200_000)).toBe(170_000);
    expect(defaultOpenCodeCompactionTrigger(100_000)).toBe(84_000);
    expect(defaultOpenCodeCompactionTrigger(10_000)).toBe(8_500);
  });

  it('validates positive integers and trigger below effective window', () => {
    expect(validateOpenCodeContext({})).toBeNull();
    expect(
      validateOpenCodeContext({
        contextTokens: 200_000,
        inputTokens: 128_000,
        outputTokens: 16_000,
        compactionTriggerTokens: 100_000,
      }),
    ).toBeNull();
    expect(validateOpenCodeContext({ contextTokens: 0 })).toContain('上下文窗口');
    expect(validateOpenCodeContext({ outputTokens: -1 })).toContain('输出上限');
    expect(
      validateOpenCodeContext({ contextTokens: 100_000, compactionTriggerTokens: 100_000 }),
    ).toContain('小于有效输入窗口');
  });

  it('drops empty fields and returns undefined when nothing configured', () => {
    expect(openCodeContextPayload({})).toBeUndefined();
    expect(openCodeContextPayload({ contextTokens: 300_000 })).toEqual({
      contextTokens: 300_000,
    });
    expect(
      openCodeContextPayload({
        contextTokens: 300_000,
        outputTokens: 16_000,
        compactionTriggerTokens: 240_000,
      }),
    ).toEqual({
      contextTokens: 300_000,
      outputTokens: 16_000,
      compactionTriggerTokens: 240_000,
    });
  });

  it('detects OpenCode profile only under ACP', () => {
    expect(isOpenCodeProfile('ACP', 'OPENCODE')).toBe(true);
    expect(isOpenCodeProfile('OPENCODE', undefined)).toBe(true);
    expect(isOpenCodeProfile('ACP', 'CODEBUDDY')).toBe(false);
    expect(isOpenCodeProfile('DEFAULT', 'OPENCODE')).toBe(false);
  });
});
