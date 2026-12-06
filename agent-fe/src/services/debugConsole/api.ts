/**
 * 调试台专用 API（非 session CRUD）
 */
import { post } from '../request';
import type { UserInputRespondParam } from '@/types';

export const debugConsoleApi = {
  userInputRespond: (param: UserInputRespondParam) =>
    post<void>('/api/v1/debug-console/user-input/respond', param),
  /** 用户主动取消本轮（run 与 SSE 解耦，断流不停跑，须显式取消） */
  cancelRun: (runId: string) => post<void>('/api/v1/debug-console/cancel', { run_id: runId }),
};
