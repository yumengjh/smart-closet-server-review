// Only controlled summaries leave the runtime. SDK error messages can contain entire requests.
export const failureMessages = {
  INPUT_LIMIT: '本轮模型输入已达到上限，请缩小查询范围。',
  MODEL_LIMIT: '本轮模型调用已达到上限。',
  TRACE_FAILED: '决策追踪未能保存。',
  PERMIT_FAILED: '模型资源许可未能确认。',
  GLOBAL_MODEL_BUDGET_EXCEEDED: '全站今日模型调用额度已用完，请明天再试。',
  EMPTY_MODEL_OUTPUT: '模型没有返回回复。',
  TIMEOUT: '模型或工具请求超时或已取消。',
  SCHEMA_ERROR: '工具参数未通过校验。',
  PROVIDER_ERROR: '模型服务请求失败。',
  PROVIDER_UNAVAILABLE: '模型服务暂时不可用，请稍后再试。',
  NETWORK_ERROR: '模型或工具连接失败。',
  RUNTIME_ERROR: '模型或工具请求未完成。',
} as const
export class RuntimeFailure extends Error {
  constructor(public errorType: keyof typeof failureMessages) { super(failureMessages[errorType]); this.name = 'RuntimeFailure' }
}
export function runtimeFailure(error: unknown): RuntimeFailure {
  if (error instanceof RuntimeFailure) return error
  const e = error as { name?: string; status?: number; code?: string; cause?: { code?: string } }
  if (['AbortError', 'TimeoutError'].includes(e?.name || '')) return new RuntimeFailure('TIMEOUT')
  if (['ZodError', 'ToolInputParsingException'].includes(e?.name || '')) return new RuntimeFailure('SCHEMA_ERROR')
  // Statuses that mean the upstream is unavailable feed the server's model health (design 模型调配 第六节); others stay PROVIDER_ERROR.
  if (typeof e?.status === 'number') return new RuntimeFailure([401, 403, 408, 429, 500, 502, 503, 504, 529].includes(e.status) ? 'PROVIDER_UNAVAILABLE' : 'PROVIDER_ERROR')
  if (['ECONNREFUSED', 'ECONNRESET', 'ENOTFOUND', 'UND_ERR_SOCKET'].includes(e?.code || e?.cause?.code || '')) return new RuntimeFailure('NETWORK_ERROR')
  return new RuntimeFailure('RUNTIME_ERROR')
}
