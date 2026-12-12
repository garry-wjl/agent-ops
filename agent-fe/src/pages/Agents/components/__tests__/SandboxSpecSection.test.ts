/**
 * SandboxSpecSection 环境变量行 ↔ Record 互转；请求头映射压缩。
 */
import { describe, expect, it } from 'vitest';
import {
  DEFAULT_SANDBOX_SPEC,
  SANDBOX_SPEC_OPTIONS,
  envRecordToRows,
  envRowsToRecord,
  headerEnvMappingsToParam,
  resolveSandboxSpecLevel,
  sandboxSpecLabel,
  sandboxSpecOption,
} from '../SandboxSpecSection';

describe('SandboxSpecSection env helpers', () => {
  it('DEFAULT_SANDBOX_SPEC keeps sandbox on with 2C4G', () => {
    expect(DEFAULT_SANDBOX_SPEC.sandboxEnabled).toBe(true);
    expect(DEFAULT_SANDBOX_SPEC.sandboxSpecLevel).toBe('2C4G');
    expect(DEFAULT_SANDBOX_SPEC.sandboxEnv).toEqual([]);
    expect(DEFAULT_SANDBOX_SPEC.headerEnvInjectEnabled).toBe(false);
    expect(DEFAULT_SANDBOX_SPEC.headerEnvMappings).toEqual([]);
  });

  it('只暴露 1C2G / 2C4G / 4C8G 三档规格', () => {
    expect(SANDBOX_SPEC_OPTIONS.map((o) => o.level)).toEqual([
      '1C2G',
      '2C4G',
      '4C8G',
    ]);
    expect(sandboxSpecOption('1C2G')).toMatchObject({
      cpu: 1,
      memoryMb: 2048,
    });
    expect(sandboxSpecOption('4C8G')).toMatchObject({
      cpu: 4,
      memoryMb: 8192,
    });
    expect(sandboxSpecOption(undefined).level).toBe('2C4G');
    expect(sandboxSpecOption('unknown').level).toBe('2C4G');
  });

  it('从沙箱资产 CPU/内存反推规格，旧规格回退 2C4G', () => {
    expect(resolveSandboxSpecLevel(1, 2048)).toBe('1C2G');
    expect(resolveSandboxSpecLevel(2, 4096)).toBe('2C4G');
    expect(resolveSandboxSpecLevel(4, 8192)).toBe('4C8G');
    expect(resolveSandboxSpecLevel(0.5, 1024)).toBe('2C4G');
    expect(resolveSandboxSpecLevel(undefined, undefined)).toBe('2C4G');
  });

  it('规格展示文案标注旧规格', () => {
    expect(sandboxSpecLabel(1, 2048)).toBe('1核2G');
    expect(sandboxSpecLabel(0.5, 1024)).toBe('0.5 核 / 1024 MB（旧规格）');
  });

  it('envRecordToRows maps object to rows', () => {
    expect(envRecordToRows({ API_KEY: 'secret', FLAG: '1' })).toEqual([
      { key: 'API_KEY', value: 'secret' },
      { key: 'FLAG', value: '1' },
    ]);
    expect(envRecordToRows(null)).toEqual([]);
    expect(envRecordToRows(undefined)).toEqual([]);
  });

  it('envRowsToRecord skips blank keys', () => {
    expect(
      envRowsToRecord([
        { key: ' FOO ', value: 'bar' },
        { key: '', value: 'x' },
        { key: '  ', value: 'y' },
      ]),
    ).toEqual({ FOO: 'bar' });
    expect(envRowsToRecord([])).toBeUndefined();
    expect(envRowsToRecord(null)).toBeUndefined();
  });

  it('headerEnvMappingsToParam skips blank rows', () => {
    expect(
      headerEnvMappingsToParam([
        { headerName: ' X-User-Id ', envName: ' USER_ID ' },
        { headerName: '', envName: 'X' },
        { headerName: 'H', envName: '' },
      ]),
    ).toEqual([{ headerName: 'X-User-Id', envName: 'USER_ID' }]);
    expect(headerEnvMappingsToParam([])).toBeUndefined();
    expect(headerEnvMappingsToParam(null)).toBeUndefined();
  });
});
