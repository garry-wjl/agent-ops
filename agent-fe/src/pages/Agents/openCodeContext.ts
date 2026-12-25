import { isAcpEngine } from '@/types';
import type { OpenCodeContextSetting } from '@/types';

export const OPENCODE_DEFAULT_CONTEXT_TOKENS = 200_000;
export const OPENCODE_DEFAULT_OUTPUT_TOKENS = 32_000;

const RESERVE_MIN = 16_000;
const RESERVE_SHARE = 0.15;

/** 是否 OpenCode 画像（仅该画像消费 openCodeContext 配置）。 */
export function isOpenCodeProfile(
  engine?: string | null,
  profile?: string | null,
): boolean {
  return isAcpEngine(engine) && (profile ?? 'OPENCODE') === 'OPENCODE';
}

function positive(value?: number): number | undefined {
  return typeof value === 'number' && Number.isFinite(value) && value > 0
    ? value
    : undefined;
}

/** 按 OpenCode 规则计算有效输入窗口：min(input, context)，缺省按 OpenCode 默认值。 */
export function effectiveOpenCodeInputWindow(
  config?: OpenCodeContextSetting,
): number {
  const context = positive(config?.contextTokens) ?? OPENCODE_DEFAULT_CONTEXT_TOKENS;
  const input = positive(config?.inputTokens);
  return input != null ? Math.min(input, context) : context;
}

/** OpenCode 默认自动压缩触发点：窗口减去 max(15%, 16000) 的保留空间。 */
export function defaultOpenCodeCompactionTrigger(window: number): number {
  const reserve = Math.max(
    Math.floor(window * RESERVE_SHARE),
    window >= 2 * RESERVE_MIN ? RESERVE_MIN : 0,
  );
  return window - reserve;
}

/** 校验非空配置字段；返回首个错误文案，null 表示通过。 */
export function validateOpenCodeContext(
  config?: OpenCodeContextSetting,
): string | null {
  const fields: Array<[number | undefined, string]> = [
    [config?.contextTokens, '上下文窗口'],
    [config?.inputTokens, '输入窗口'],
    [config?.outputTokens, '输出上限'],
    [config?.compactionTriggerTokens, '自动压缩触发点'],
  ];
  for (const [value, label] of fields) {
    if (value != null && (!Number.isInteger(value) || value <= 0)) {
      return `${label}必须为正整数`;
    }
  }
  if (config?.compactionTriggerTokens != null) {
    const window = effectiveOpenCodeInputWindow(config);
    if (config.compactionTriggerTokens >= window) {
      return `自动压缩触发点必须小于有效输入窗口 ${window} tokens`;
    }
  }
  return null;
}

/** 剥离未填字段；全部留空时返回 undefined，避免写入空对象。 */
export function openCodeContextPayload(
  config?: OpenCodeContextSetting,
): OpenCodeContextSetting | undefined {
  if (!config) return undefined;
  const next: OpenCodeContextSetting = {};
  if (config.contextTokens != null) next.contextTokens = config.contextTokens;
  if (config.inputTokens != null) next.inputTokens = config.inputTokens;
  if (config.outputTokens != null) next.outputTokens = config.outputTokens;
  if (config.compactionTriggerTokens != null) {
    next.compactionTriggerTokens = config.compactionTriggerTokens;
  }
  return Object.keys(next).length > 0 ? next : undefined;
}
