/**
 * Agent 编辑页「沙箱」独立区块。
 * 放在系统提示词与「工具与上下文」之间，不进 Tab。默认开启。
 * 启用后选择三档固定规格，并配置容器环境变量与 Invoke 请求头→环境变量映射。
 */
import { Button, Empty, Input, Radio, Space, Switch, Typography } from 'antd';
import { MinusCircleOutlined, PlusOutlined } from '@ant-design/icons';
import type { SandboxSpecLevel } from '@/types';
import type { ToolsContextValue } from './ToolsContextSection';

const COLOR = {
  textSecondary: '#45556C',
  textMuted: '#90A1B9',
  border: '#E2E8F0',
} as const;

/** 三档固定规格；与后端 SandboxSpecPreset 保持一致。 */
export interface SandboxSpecOption {
  level: SandboxSpecLevel;
  label: string;
  cpu: number;
  memoryMb: number;
}

export const SANDBOX_SPEC_OPTIONS: readonly SandboxSpecOption[] = [
  { level: '1C2G', label: '1核2G', cpu: 1, memoryMb: 2048 },
  { level: '2C4G', label: '2核4G', cpu: 2, memoryMb: 4096 },
  { level: '4C8G', label: '4核8G', cpu: 4, memoryMb: 8192 },
] as const;

/** 新建 Agent 默认 2核4G（与当前 OpenCode 模板一致）。 */
export const DEFAULT_SANDBOX_SPEC_LEVEL: SandboxSpecLevel = '2C4G';

/** 按规格编码取固定值；未知编码回退默认档。 */
export function sandboxSpecOption(level?: string | null): SandboxSpecOption {
  return (
    SANDBOX_SPEC_OPTIONS.find((option) => option.level === level) ??
    SANDBOX_SPEC_OPTIONS.find((option) => option.level === DEFAULT_SANDBOX_SPEC_LEVEL)!
  );
}

/** 从沙箱资产 CPU/内存反推规格档位；旧规格（如 0.5C/1G）回退默认档。 */
export function resolveSandboxSpecLevel(
  cpu?: number | null,
  memoryMb?: number | null,
): SandboxSpecLevel {
  return (
    SANDBOX_SPEC_OPTIONS.find(
      (option) => option.cpu === cpu && option.memoryMb === memoryMb,
    )?.level ?? DEFAULT_SANDBOX_SPEC_LEVEL
  );
}

/** 规格展示文案；非三档旧值标注「旧规格」。 */
export function sandboxSpecLabel(
  cpu?: number | null,
  memoryMb?: number | null,
): string {
  const matched = SANDBOX_SPEC_OPTIONS.find(
    (option) => option.cpu === cpu && option.memoryMb === memoryMb,
  );
  if (matched) return matched.label;
  return `${cpu ?? '-'} 核 / ${memoryMb ?? '-'} MB（旧规格）`;
}

/** 新建 Agent 时的沙箱默认值（默认开启）。 */
export const DEFAULT_SANDBOX_SPEC = {
  sandboxEnabled: true,
  sandboxSpecLevel: DEFAULT_SANDBOX_SPEC_LEVEL,
  sandboxEnv: [] as SandboxEnvRow[],
  headerEnvInjectEnabled: false,
  headerEnvMappings: [] as HeaderEnvMappingRow[],
} as const;

/** 环境变量编辑行（前端表单态；提交时压成 Record）。 */
export interface SandboxEnvRow {
  key: string;
  value: string;
}

/** 请求头 → 环境变量映射编辑行。 */
export interface HeaderEnvMappingRow {
  headerName: string;
  envName: string;
}

/** 将映射行压成提交用数组；跳过空 header / env。 */
export function headerEnvMappingsToParam(
  rows?: HeaderEnvMappingRow[] | null,
): HeaderEnvMappingRow[] | undefined {
  if (!rows?.length) return undefined;
  const out = rows
    .map((r) => ({
      headerName: r.headerName?.trim() ?? '',
      envName: r.envName?.trim() ?? '',
    }))
    .filter((r) => r.headerName && r.envName);
  return out.length ? out : undefined;
}

export interface SandboxSpecSectionProps {
  value: ToolsContextValue;
  onChange: (next: ToolsContextValue) => void;
}

/** 将 env 对象转为可编辑行；空对象 → 空数组。 */
export function envRecordToRows(
  env?: Record<string, string> | null,
): SandboxEnvRow[] {
  if (!env) return [];
  return Object.entries(env).map(([key, value]) => ({
    key,
    value: value ?? '',
  }));
}

/** 将编辑行压成提交用 Record；跳过空 key。 */
export function envRowsToRecord(
  rows?: SandboxEnvRow[] | null,
): Record<string, string> | undefined {
  if (!rows?.length) return undefined;
  const out: Record<string, string> = {};
  for (const row of rows) {
    const k = row.key?.trim();
    if (!k) continue;
    out[k] = row.value ?? '';
  }
  return Object.keys(out).length ? out : undefined;
}

export default function SandboxSpecSection({
  value,
  onChange,
}: SandboxSpecSectionProps) {
  const patch = (p: Partial<ToolsContextValue>) => onChange({ ...value, ...p });
  const enabled = value.sandboxEnabled !== false;
  const selectedSpec = sandboxSpecOption(value.sandboxSpecLevel);
  const envRows = value.sandboxEnv ?? [];
  const headerInject = Boolean(value.headerEnvInjectEnabled);
  const headerRows = value.headerEnvMappings ?? [];

  const patchEnvRow = (index: number, next: Partial<SandboxEnvRow>) => {
    const rows = envRows.map((r, i) => (i === index ? { ...r, ...next } : r));
    patch({ sandboxEnv: rows });
  };

  const addEnvRow = () => {
    patch({ sandboxEnv: [...envRows, { key: '', value: '' }] });
  };

  const removeEnvRow = (index: number) => {
    patch({ sandboxEnv: envRows.filter((_, i) => i !== index) });
  };

  const patchHeaderRow = (index: number, next: Partial<HeaderEnvMappingRow>) => {
    const rows = headerRows.map((r, i) => (i === index ? { ...r, ...next } : r));
    patch({ headerEnvMappings: rows });
  };

  const addHeaderRow = () => {
    patch({
      headerEnvMappings: [...headerRows, { headerName: '', envName: '' }],
    });
  };

  const removeHeaderRow = (index: number) => {
    patch({ headerEnvMappings: headerRows.filter((_, i) => i !== index) });
  };

  return (
    <div style={{ maxWidth: 880, display: 'flex', flexDirection: 'column', gap: 12 }}>
      <Typography.Text type="secondary" style={{ fontSize: 13 }}>
        为本 Agent 配置沙箱规格。规格决定容器资源与对应沙箱模板；真正容器在创建会话时启动，可在沙箱管理只读查看。
      </Typography.Text>
      <Space align="center">
        <span style={{ color: COLOR.textSecondary }}>启用沙箱</span>
        <Switch
          checked={enabled}
          onChange={(checked) =>
            patch({
              sandboxEnabled: checked,
              sandboxSpecLevel:
                value.sandboxSpecLevel ?? DEFAULT_SANDBOX_SPEC.sandboxSpecLevel,
              sandboxEnv: value.sandboxEnv ?? [],
              headerEnvInjectEnabled: value.headerEnvInjectEnabled ?? false,
              headerEnvMappings: value.headerEnvMappings ?? [],
            })
          }
        />
        {value.sandboxRef ? (
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            资产 {value.sandboxRef}
          </Typography.Text>
        ) : null}
      </Space>
      {enabled ? (
        <>
          <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
            <span style={{ color: COLOR.textSecondary }}>沙箱规格</span>
            <Radio.Group
              value={selectedSpec.level}
              onChange={(e) =>
                patch({ sandboxSpecLevel: e.target.value as SandboxSpecLevel })
              }
              style={{ display: 'flex', gap: 12, width: '100%' }}
            >
              {SANDBOX_SPEC_OPTIONS.map((option) => (
                <Radio.Button
                  key={option.level}
                  value={option.level}
                  style={{
                    flex: 1,
                    height: 'auto',
                    padding: '12px 16px',
                    textAlign: 'left',
                  }}
                >
                  <div style={{ fontWeight: 600 }}>{option.label}</div>
                  <div style={{ fontSize: 12, color: COLOR.textMuted, marginTop: 2 }}>
                    {option.cpu} vCPU · {option.memoryMb / 1024} GB 内存
                  </div>
                </Radio.Button>
              ))}
            </Radio.Group>
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              平台按所选规格自动匹配对应沙箱模板；切换规格对新会话生效。
            </Typography.Text>
          </div>
          <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
            <Typography.Text style={{ color: COLOR.textSecondary, fontSize: 13 }}>
              环境变量
              <Typography.Text type="secondary" style={{ marginLeft: 8, fontSize: 12 }}>
                创建沙箱时注入到容器；敏感值展示时已打码，可点开查看/编辑
              </Typography.Text>
            </Typography.Text>
            {envRows.map((row, index) => (
              <Space key={index} align="start" style={{ width: '100%' }} wrap>
                <Input
                  placeholder="KEY"
                  value={row.key}
                  style={{ width: 200 }}
                  onChange={(e) => patchEnvRow(index, { key: e.target.value })}
                />
                <Input.Password
                  placeholder="VALUE"
                  value={row.value}
                  style={{ width: 320 }}
                  visibilityToggle
                  onChange={(e) => patchEnvRow(index, { value: e.target.value })}
                />
                <Button
                  type="text"
                  danger
                  icon={<MinusCircleOutlined />}
                  onClick={() => removeEnvRow(index)}
                  aria-label="删除环境变量"
                />
              </Space>
            ))}
            <Button
              type="dashed"
              icon={<PlusOutlined />}
              onClick={addEnvRow}
              style={{ width: 200, borderColor: COLOR.border }}
            >
              添加环境变量
            </Button>
          </div>
          <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
            <Space align="center">
              <span style={{ color: COLOR.textSecondary }}>
                是否将接口请求头转换为环境变量？
              </span>
              <Switch
                checked={headerInject}
                onChange={(checked) =>
                  patch({
                    headerEnvInjectEnabled: checked,
                    headerEnvMappings: value.headerEnvMappings ?? [],
                  })
                }
              />
            </Space>
            {headerInject ? (
              <>
                <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                  Invoke / 调试调用时，按下列映射把入站请求头写入沙箱环境变量（仅本
                  Agent 生效）
                </Typography.Text>
                {headerRows.map((row, index) => (
                  <Space key={index} align="start" style={{ width: '100%' }} wrap>
                    <Input
                      placeholder="请求头名，如 X-User-Id"
                      value={row.headerName}
                      style={{ width: 240 }}
                      onChange={(e) =>
                        patchHeaderRow(index, { headerName: e.target.value })
                      }
                    />
                    <Input
                      placeholder="环境变量名，如 USER_ID"
                      value={row.envName}
                      style={{ width: 240 }}
                      onChange={(e) =>
                        patchHeaderRow(index, { envName: e.target.value })
                      }
                    />
                    <Button
                      type="text"
                      danger
                      icon={<MinusCircleOutlined />}
                      onClick={() => removeHeaderRow(index)}
                      aria-label="删除请求头映射"
                    />
                  </Space>
                ))}
                <Button
                  type="dashed"
                  icon={<PlusOutlined />}
                  onClick={addHeaderRow}
                  style={{ width: 240, borderColor: COLOR.border }}
                >
                  添加映射
                </Button>
              </>
            ) : null}
          </div>
        </>
      ) : (
        <Empty
          image={Empty.PRESENTED_IMAGE_SIMPLE}
          description={
            <span style={{ color: COLOR.textMuted }}>
              未启用沙箱时，Agent 不挂载远程代码执行环境
            </span>
          }
        />
      )}
    </div>
  );
}
